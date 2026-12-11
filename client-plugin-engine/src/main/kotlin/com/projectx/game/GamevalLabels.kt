package com.projectx.game

import world.gregs.voidps.cache.Cache
import world.gregs.voidps.gameval.Gameval

/** Spot anims have no gameval names; they borrow the name of the seq their definition plays. */
fun spotAnimName(spotAnimId: Int): String? = spotAnimName(spotAnimId, { Cache.spotAnim(it)?.animationId }, Gameval::seq)

fun spotAnimLabel(spotAnimId: Int): String = labelled(spotAnimId, spotAnimName(spotAnimId))

internal fun spotAnimName(spotAnimId: Int, animationOf: (Int) -> Int?, seqName: (Int) -> String?): String? {
    val animationId = animationOf(spotAnimId) ?: return null
    return if (animationId < 0) null else seqName(animationId)
}

internal fun labelled(id: Int, name: String?): String = name?.let { "$it ($id)" } ?: id.toString()
