// SPDX-License-Identifier: GPL-3.0-or-later
// Anki Puente: plan semanal y exámenes guardados dentro de la colección, para que viajen por AnkiWeb.

package com.ichi2.anki.puente

import com.ichi2.anki.libanki.Collection
import org.json.JSONArray
import org.json.JSONObject

/**
 * El plan (lo escribe Claude Code desde la PC con AnkiMCP) y los exámenes (desde la PC o el celular)
 * viven como JSON en la descripción del mazo vacío [MAZO], dentro de un comentario HTML para que no se vea.
 * Las descripciones de mazo sincronizan por AnkiWeb, así que no hace falta servidor propio.
 */
object PuenteAlmacen {
    const val MAZO = "_Puente"
    private const val INICIO = "<!--PUENTE"
    private const val FIN = "PUENTE-->"

    fun leer(col: Collection): JSONObject {
        val deck = col.decks.byName(MAZO) ?: return JSONObject()
        val desc = deck.description
        val i = desc.indexOf(INICIO)
        val j = desc.indexOf(FIN)
        if (i < 0 || j <= i) return JSONObject()
        return try {
            JSONObject(desc.substring(i + INICIO.length, j))
        } catch (e: Exception) {
            JSONObject()
        }
    }

    fun escribir(
        col: Collection,
        datos: JSONObject,
    ) {
        col.decks.id(MAZO)
        val deck = col.decks.byName(MAZO) ?: return
        val visible =
            "Mazo técnico de Anki Puente: guarda tu plan semanal y tus exámenes. No le agregues tarjetas ni lo borres."
        deck.description = "$visible\n$INICIO${datos}$FIN"
        col.decks.save(deck)
    }

    /** Exámenes con fecha de hoy en adelante (los vencidos desaparecen solos). [hoyIso] = yyyy-MM-dd. */
    fun examenesActivos(
        datos: JSONObject,
        hoyIso: String,
    ): JSONArray {
        val todos = datos.optJSONArray("examenes") ?: JSONArray()
        val out = JSONArray()
        for (k in 0 until todos.length()) {
            val ex = todos.optJSONObject(k) ?: continue
            if (ex.optString("fecha") >= hoyIso) out.put(ex)
        }
        return out
    }
}
