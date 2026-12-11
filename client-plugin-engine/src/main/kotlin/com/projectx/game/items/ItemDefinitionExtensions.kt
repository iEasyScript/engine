package com.projectx.game.items

import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.ObjType

private const val ABSENT = -1

/** The recipe ingredients named by the obj's `recipe_ingredient_*` params, in order. */
fun ObjType.getMaterials(): List<Item> = materialsFrom({ getParamInt(it, ABSENT) }) { enumId, key -> Cache.enum(enumId)?.map?.get(key) as? Int }
