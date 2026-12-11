package com.projectx.game.items

import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.ObjType

private const val INGREDIENTS = 6
private const val INGREDIENT_TYPE_PARAM = 2655
private const val INGREDIENT_AMOUNT_PARAM = 2665
private const val INGREDIENT_ENUM_PARAM = 2675
private const val ABSENT = -1

/** The recipe ingredients named by the obj's `recipe_ingredient_*` params, in order. */
fun ObjType.getMaterials(): List<Item> = materialsFrom({ getParamInt(it, ABSENT) }) { enumId, key -> Cache.enum(enumId)?.map?.get(key) as? Int }

internal fun materialsFrom(param: (Int) -> Int, enumValue: (enumId: Int, key: Int) -> Int?): List<Item> {
    val materials = ArrayList<Item>()
    try {
        for (index in 0 until INGREDIENTS) {
            ingredient(index, param, enumValue)?.let(materials::add)
        }
    } catch (_: Exception) {
    }
    return materials
}

private fun ingredient(index: Int, param: (Int) -> Int, enumValue: (Int, Int) -> Int?): Item? {
    val typeParam = INGREDIENT_TYPE_PARAM + index
    val type = param(typeParam)
    val amount = param(INGREDIENT_AMOUNT_PARAM + index)
    if (type != ABSENT) return if (amount != ABSENT) Item(type, amount) else Item(type)
    if (amount == ABSENT) return null
    val enumId = param(INGREDIENT_ENUM_PARAM + index).takeIf { it != ABSENT } ?: 0
    return enumValue(enumId, typeParam)?.let { Item(it, amount) }
}
