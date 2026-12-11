package com.projectx.game.farming

import world.gregs.voidps.gameval.Gameval

enum class PatchCategory(val displayName: String, val primary: Boolean, val checkHealth: Boolean, val bearsProduce: Boolean) {
    HERB("Herb", true, false, false),
    FLOWER("Flower", true, false, false),
    CACTUS("Cactus", true, true, true),
    BUSH("Bush", true, true, true),
    FRUIT_TREE("Fruit Tree", true, true, true),
    ALLOTMENT("Allotment", false, false, false),
    HOPS("Hops", false, false, false),
    TREE("Tree", false, true, false),
    CALQUAT("Calquat", false, true, true),
    SPIRIT_TREE("Spirit Tree", false, true, false);

    val plural: String get() = "$displayName Patches"
}

data class PatchDef(val locId: Int, val category: PatchCategory) {
    val name: String get() = FarmingPatches.displayName(locId)
}

object FarmingPatches {
    private val places: Map<PatchCategory, List<Pair<Int, String>>> = mapOf(
        PatchCategory.HERB to listOf(
            8150 to "Falador", 8151 to "Catherby", 8152 to "Ardougne", 8153 to "Canifis", 93287 to "Prifddinas",
            136765 to "Havenhythe", 12230 to "Druid", 18816 to "Trollheim", 104327 to "Wilderness",
        ),
        PatchCategory.FLOWER to listOf(
            7847 to "Falador", 7848 to "Catherby", 7849 to "Ardougne", 7850 to "Canifis", 134120 to "Prifddinas",
            136763 to "Havenhythe",
        ),
        PatchCategory.CACTUS to listOf(
            7771 to "Al Kharid", 109546 to "Menaphos", 114470 to "Anachronia", 122609 to "Het's Oasis",
        ),
        PatchCategory.BUSH to listOf(
            7577 to "Champions' Guild", 7578 to "Rimmington", 7579 to "Etceteria", 7580 to "Ardougne", 93285 to "Prifddinas",
        ),
        PatchCategory.FRUIT_TREE to listOf(
            7962 to "Gnome Stronghold", 7963 to "Tree Gnome Village", 7964 to "Brimhaven", 7965 to "Catherby",
            28919 to "Lletya", 94323 to "Prifddinas", 136764 to "Havenhythe",
        ),
        PatchCategory.ALLOTMENT to listOf(
            8550 to "Falador North", 8551 to "Falador South", 8552 to "Catherby North", 8553 to "Catherby South",
            8554 to "Ardougne North", 8555 to "Ardougne South", 8556 to "Canifis North", 8557 to "Canifis South",
            21950 to "Harmony", 136786 to "Havenhythe North", 136787 to "Havenhythe South",
        ),
        PatchCategory.HOPS to listOf(
            8173 to "Yanille", 8174 to "Entrana", 8175 to "Lumbridge", 8176 to "Seers' Village",
        ),
        PatchCategory.TREE to listOf(
            8388 to "Taverley", 8389 to "Falador", 8390 to "Varrock", 8391 to "Lumbridge", 19147 to "Gnome Stronghold",
            93288 to "Prifddinas", 125581 to "Woodcutter's Grove", 136781 to "Havenhythe",
        ),
        PatchCategory.CALQUAT to listOf(7807 to "Karamja"),
        PatchCategory.SPIRIT_TREE to listOf(
            8338 to "Port Sarim", 8382 to "Etceteria", 8383 to "Brimhaven", 114572 to "Manor Farm",
        ),
    )

    private val placeNames: Map<Int, String> = places.values.flatten().toMap()

    private val tokenNames = mapOf(
        "wildy" to "Wilderness",
        "druid" to "Druid",
        "myarm" to "My Arm's",
        "veg" to "Allotment",
        "herbpatch" to "Herb",
    )

    val byCategory: Map<PatchCategory, List<PatchDef>> = PatchCategory.entries.associateWith { category ->
        places[category].orEmpty().map { (locId, _) -> PatchDef(locId, category) }
    }

    val all: List<PatchDef> = byCategory.values.flatten()

    fun displayName(locId: Int): String =
        placeNames[locId] ?: Gameval.loc(locId)?.let(::labelFromGameval) ?: "Patch $locId"

    internal fun labelFromGameval(gameval: String): String =
        gameval.removePrefix("farming_")
            .split('_')
            .filter { it.isNotEmpty() && it != "patch" }
            .joinToString(" ") { token -> tokenNames[token] ?: token.replaceFirstChar(Char::uppercaseChar) }
}
