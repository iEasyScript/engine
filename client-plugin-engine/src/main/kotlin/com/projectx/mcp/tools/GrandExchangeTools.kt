package com.projectx.mcp.tools

import com.projectx.script.api.GrandExchange
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

object GrandExchangeTools {
    fun register(server: Server): Int {
        server.tool(
            "get_grand_exchange",
            "Snapshot of the Grand Exchange through the script API: offers, collectable items and the offer setup screen. " +
                "Returns supported, open, setup {slot, item_id, quantity, price, market_price}, search_results {slot, name}, " +
                "offers {slot, status, type, item_id, item_name, price, quantity, completed_quantity, completed_gold} and " +
                "collectable {slot, item_id, name, amount}.",
        ) { safeJsonCall("get_grand_exchange") { snapshot() } }
        return 1
    }

    private fun JsonObjectBuilder.snapshot() {
        requireLoggedIn()
        put("supported", GrandExchange.isSupported)
        put("open", GrandExchange.isOpen)
        putJsonObject("setup") {
            put("slot", GrandExchange.setupSlot)
            put("item_id", GrandExchange.setupItemId)
            put("quantity", GrandExchange.setupQuantity)
            put("price", GrandExchange.setupPrice)
            put("market_price", GrandExchange.setupMarketPrice)
        }
        putRows("search_results", GrandExchange.searchResults().map { (slot, name) ->
            buildJsonObject {
                put("slot", slot)
                put("name", name)
            }
        })
        putRows("offers", GrandExchange.offers().map { offer ->
            buildJsonObject {
                put("slot", offer.slot)
                put("status", offer.status.name)
                put("type", offer.type.name)
                put("item_id", offer.itemId)
                put("item_name", offer.itemName)
                put("price", offer.price)
                put("quantity", offer.quantity)
                put("completed_quantity", offer.completedQuantity)
                put("completed_gold", offer.completedGold)
            }
        })
        putRows("collectable", (0 until GrandExchange.SLOT_COUNT).flatMap { slot ->
            GrandExchange.collectable(slot).map { item ->
                buildJsonObject {
                    put("slot", slot)
                    put("item_id", item.id)
                    put("name", item.name)
                    put("amount", item.amount)
                }
            }
        })
    }
}
