@file:Suppress("unused")

package me.kub94ek.kubLib.attribute

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.datacomponent.item.ItemAttributeModifiers
import io.papermc.paper.datacomponent.item.attribute.AttributeModifierDisplay
import me.kub94ek.kubLib.KubLib
import me.kub94ek.kubLib.attribute.AttributeRegistry.CustomAttribute
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeModifier
import org.bukkit.attribute.AttributeModifier.Operation
import org.bukkit.entity.Player
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import java.math.RoundingMode
import java.text.DecimalFormat
import kotlin.math.absoluteValue
import kotlin.math.max
import kotlin.math.min

fun ItemStack.addCustomModifier(attribute: CustomAttribute, attributeModifier: AttributeModifier) {
    KubLib.getInstance().attributeRegistry.applyCustomModifier(this, attribute, attributeModifier)
}
fun Player.getCustomModifiers(attribute: CustomAttribute): List<AttributeModifier> =
    KubLib.getInstance().attributeRegistry.getPlayerCustomModifiers(this, attribute)

fun Player.addCustomModifier(attribute: CustomAttribute, attributeModifier: AttributeModifier) {
    KubLib.getInstance().attributeRegistry.addPlayerCustomModifier(this, attribute, attributeModifier)
}

class AttributeRegistry {
    private val dummyAttribute = Attribute.TEMPT_RANGE
    private val validEquipmentSlots = listOf(
        EquipmentSlot.HAND,
        EquipmentSlot.OFF_HAND,
        EquipmentSlot.HEAD,
        EquipmentSlot.CHEST,
        EquipmentSlot.LEGS,
        EquipmentSlot.FEET
    )

    //private val playerModifierCache: MutableMap<UUID, MutableMap<NamespacedKey, MutableList<AttributeModifier>>> =
    //    mutableMapOf()

    private val registeredAttributes: MutableMap<NamespacedKey, CustomAttribute> = mutableMapOf()

    fun getAttribute(key: NamespacedKey): CustomAttribute? = registeredAttributes[key]

    fun addPlayerCustomModifier(player: Player, attribute: CustomAttribute, attributeModifier: AttributeModifier) {
        val playerCustomAttributeModifiers =
            player.persistentDataContainer.getOrDefault(
                CUSTOM_ATTRIBUTE_MODIFIERS_KEY,
                PersistentDataType.TAG_CONTAINER,
                player.persistentDataContainer.adapterContext.newPersistentDataContainer()
            )

        val customAttributeModifiers =
            playerCustomAttributeModifiers.getOrDefault(
                attribute.id,
                PersistentDataType.LIST.dataContainers(),
                mutableListOf<PersistentDataContainer>()
            ).toMutableList()

        val attributeContainer = playerCustomAttributeModifiers.adapterContext.newPersistentDataContainer()
        attributeContainer[MODIFIER_ID_KEY, PersistentDataType.STRING] = attributeModifier.key.toString()
        attributeContainer[MODIFIER_AMOUNT_KEY, PersistentDataType.DOUBLE] = attributeModifier.amount
        attributeContainer[MODIFIER_OPERATION_KEY, PersistentDataType.INTEGER] = when (attributeModifier.operation) {
            Operation.ADD_NUMBER -> 0
            Operation.ADD_SCALAR -> 1
            Operation.MULTIPLY_SCALAR_1 -> 2
        }

        customAttributeModifiers.add(attributeContainer)

        playerCustomAttributeModifiers[attribute.id, PersistentDataType.LIST.dataContainers()] =
            customAttributeModifiers

        player.persistentDataContainer[CUSTOM_ATTRIBUTE_MODIFIERS_KEY, PersistentDataType.TAG_CONTAINER] =
            playerCustomAttributeModifiers
    }

    fun registerAttribute(attribute: CustomAttribute) {
        registeredAttributes[attribute.id] = attribute
    }

    @Suppress("UnstableApiUsage")
    fun applyCustomModifier(item: ItemStack, attribute: CustomAttribute, attributeModifier: AttributeModifier) {
        val current = item.getDataOrDefault(DataComponentTypes.ATTRIBUTE_MODIFIERS, null)

        val resultingModifiers = ItemAttributeModifiers.itemAttributes()
        current?.modifiers()?.forEach {
            resultingModifiers.addModifier(it.attribute(), it.modifier(), it.display())
        }

        resultingModifiers.addModifier(
            dummyAttribute, getUsedModifier(attribute, attributeModifier),
            AttributeModifierDisplay.override { attribute.createFakeTranslatable(attributeModifier) })

        item.setData(DataComponentTypes.ATTRIBUTE_MODIFIERS, resultingModifiers.build())
    }

    fun calculatePlayerValue(player: Player, attribute: CustomAttribute): Double {
        val modifiers: MutableList<AttributeModifier> = mutableListOf()
        val equipment = player.equipment
        validEquipmentSlots.forEach {
            val itemModifiers = equipment.getItem(it).itemMeta
                ?.getAttributeModifiers(dummyAttribute)

            if (itemModifiers.isNullOrEmpty()) return@forEach

            modifiers.addAll(itemModifiers.filterBySlot(it).filterByAttribute(attribute))
        }

        modifiers.addAll(player.getCustomModifiers(attribute))

        return calculateValue(attribute, modifiers)
    }



    fun getPlayerCustomModifiers(player: Player, attribute: CustomAttribute): List<AttributeModifier> {
        val modifiers: MutableList<AttributeModifier> = mutableListOf()

        val playerAttributeModifiersContainer =
            player.persistentDataContainer[CUSTOM_ATTRIBUTE_MODIFIERS_KEY, PersistentDataType.TAG_CONTAINER]
        if (playerAttributeModifiersContainer != null) {
            val playerAttributeModifiers =
                playerAttributeModifiersContainer[attribute.id, PersistentDataType.LIST.dataContainers()]
            playerAttributeModifiers?.forEach {
                val id = NamespacedKey.fromString(
                    it[MODIFIER_ID_KEY, PersistentDataType.STRING] ?: return@forEach
                ) ?: return@forEach
                val amount = it[MODIFIER_AMOUNT_KEY, PersistentDataType.DOUBLE] ?: return@forEach
                val operation = when (it[MODIFIER_OPERATION_KEY, PersistentDataType.INTEGER]) {
                    0 -> Operation.ADD_NUMBER
                    1 -> Operation.ADD_SCALAR
                    2 -> Operation.MULTIPLY_SCALAR_1
                    else -> return@forEach
                }

                modifiers.add(AttributeModifier(id, amount, operation))
            }
        }

        return modifiers
    }

    fun Collection<AttributeModifier>.filterBySlot(slot: EquipmentSlot): Collection<AttributeModifier> {
        return this.filter {
            it.slotGroup.test(slot)
        }
    }

    fun Collection<AttributeModifier>.filterByAttribute(attribute: CustomAttribute): Collection<AttributeModifier> {
        return this.filter {
            (getFromKey(it.key) ?: return@filter false) == attribute.id
        }
    }

    fun calculateValue(attribute: CustomAttribute, modifiers: List<AttributeModifier>): Double =
        calculateValue(attribute.base, modifiers, attribute.min, attribute.max)

    // Yoinked from https://minecraft.wiki/w/Attribute#Operations
    fun calculateValue(
        base: Double, modifiers: List<AttributeModifier>,
        min: Double? = null, max: Double? = null
    ): Double {
        var total = base

        modifiers.filterByOperation(Operation.ADD_NUMBER).forEach {
            total += it.amount
        }

        var scalar = 1.0
        modifiers.filterByOperation(Operation.ADD_SCALAR).forEach {
            scalar += it.amount
        }

        total *= scalar

        modifiers.filterByOperation(Operation.MULTIPLY_SCALAR_1).forEach {
            total *= (1 + it.amount)
        }

        if (min != null) {
            total = max(total, min)
        }
        if (max != null) {
            total = min(total, max)
        }

        return total
    }

    fun Collection<AttributeModifier>.filterByOperation(operation: Operation): Collection<AttributeModifier> {
        return this.filter { it.operation == operation }
    }

    private fun getUsedKey(attribute: CustomAttribute, id: String): NamespacedKey {
        return NamespacedKey("kub_lib", attribute.finishKey(id))
    }

    private fun getUsedKey(attributeId: NamespacedKey, id: String): NamespacedKey {
        return getUsedKey(registeredAttributes[attributeId]!!, id)
    }

    private fun getFromKey(key: NamespacedKey): NamespacedKey? {
        if (key.namespace != "kub_lib") return null

        val namespacedKeyString = key.key.substringBefore('/', "")

        if (namespacedKeyString.isEmpty()) return null

        val namespaceString = namespacedKeyString.substringBefore('-', "")
        if (namespaceString.isEmpty()) return null
        val keyString = namespacedKeyString.substringAfter('-', "")
        if (keyString.isEmpty()) return null

        val idString = key.key.substringAfter('/', "")
        if (idString.isEmpty()) return null

        return NamespacedKey.fromString("$namespaceString:$keyString")!!
    }

    private fun getUsedModifier(attribute: CustomAttribute, attributeModifier: AttributeModifier): AttributeModifier {
        return AttributeModifier(
            getUsedKey(attribute.id, attributeModifier.key.toString()),
            attributeModifier.amount,
            attributeModifier.operation,
            attributeModifier.slotGroup
        )
    }

    data class CustomAttribute(
        val id: NamespacedKey,
        val fallbackName: String,
        val base: Double,
        val min: Double?,
        val max: Double?
    ) {
        private val usedKeyTemplate = "${id.namespace}-${id.key}/{}"
        fun finishKey(id: String): String {
            return usedKeyTemplate.replace("{}", id.replace(':', '-'))
        }

        fun createFakeTranslatable(modifier: AttributeModifier): TranslatableComponent {
            val amountSign = if (modifier.amount < 0) {
                "take"
            } else {
                "plus"
            }

            val modifierOperation = when (modifier.operation) {
                Operation.ADD_NUMBER -> 0
                Operation.ADD_SCALAR -> 1
                Operation.MULTIPLY_SCALAR_1 -> 2
            }

            val numberArgument = (if (modifier.operation == Operation.ADD_NUMBER) {
                modifier.amount
            } else {
                modifier.amount * 100
            }).absoluteValue

            val color = if (modifier.amount < 0) {
                NamedTextColor.RED
            } else {
                NamedTextColor.BLUE
            }

            return Component.translatable("attribute.modifier.$amountSign.$modifierOperation", color)
                .arguments(
                    Component.text(decimalFormat.format(numberArgument)),
                    Component.translatable("attribute.name.${id.namespace}.${id.key}", fallbackName)
                )
        }
        
        companion object {
            val decimalFormat = DecimalFormat("0.##").apply {
                roundingMode = RoundingMode.HALF_UP
            }
        }
    }

    companion object {
        val CUSTOM_ATTRIBUTE_MODIFIERS_KEY = NamespacedKey("kub_lib", "custom_attribute_modifiers")
        val MODIFIER_ID_KEY = NamespacedKey("kub_lib", "modifier/id")
        val MODIFIER_AMOUNT_KEY = NamespacedKey("kub_lib", "modifier/amount")
        val MODIFIER_OPERATION_KEY = NamespacedKey("kub_lib", "modifier/operation")
    }
}