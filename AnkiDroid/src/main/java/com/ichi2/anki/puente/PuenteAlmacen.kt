// SPDX-License-Identifier: GPL-3.0-or-later
// Anki Puente: plan, exámenes y registro guardados dentro de la colección, para que viajen por AnkiWeb.

package com.ichi2.anki.puente

import com.ichi2.anki.libanki.Collection
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cada dato tiene UN solo escritor, para que la PC y el celular no se pisen entre sincronizaciones:
 * - [MAZO] (`_Puente`): `plan` y `examenes`. Lo escribe solo la PC (Claude Code con AnkiMCP). El celular solo lo lee.
 * - [MAZO_REGISTRO] (`_Puente::Registro`): `registro`, `checkins`, y los `examenes` creados en el celular
 *   (más `examenes_borrados`, las marcas para quitar exámenes que vienen de la PC). Lo escribe solo el celular.
 *
 * Los datos viven como JSON en la descripción del mazo vacío, dentro de un comentario HTML para que no se vea.
 * Si el JSON de un mazo está dañado, [Danado] impide escribir encima: mejor no guardar que perder el historial.
 */
object PuenteAlmacen {
    const val MAZO = "_Puente"
    const val MAZO_REGISTRO = "_Puente::Registro"
    private const val INICIO = "<!--PUENTE"
    private const val FIN = "PUENTE-->"

    /** El JSON de un mazo técnico no se puede leer. */
    class Danado(
        val mazo: String,
    ) : Exception("El JSON de $mazo está dañado")

    private fun leerMazo(
        col: Collection,
        nombre: String,
    ): JSONObject {
        val deck = col.decks.byName(nombre) ?: return JSONObject()
        val desc = deck.description
        val i = desc.indexOf(INICIO)
        val j = desc.indexOf(FIN)
        if (i < 0 && j < 0) return JSONObject()
        if (i < 0 || j <= i) throw Danado(nombre)
        return try {
            JSONObject(desc.substring(i + INICIO.length, j))
        } catch (e: Exception) {
            throw Danado(nombre)
        }
    }

    private fun escribirMazo(
        col: Collection,
        nombre: String,
        datos: JSONObject,
    ) {
        leerMazo(col, nombre) // si está dañado lanza Danado y no se pisa
        col.decks.id(nombre)
        val deck = col.decks.byName(nombre) ?: return
        val visible =
            "Mazo técnico de Anki Puente. No le agregues tarjetas ni lo borres."
        deck.description = "$visible\n$INICIO${datos}$FIN"
        col.decks.save(deck)
    }

    /**
     * Vista unida de los dos mazos: `plan`, `examenes` (PC + celular, sin los borrados), `registro` y `checkins`.
     * Si `_Puente::Registro` aún no tiene `registro`, usa el que dejó la versión anterior dentro de `_Puente`.
     * Lanza [Danado] si alguno de los dos no se puede leer.
     */
    fun leer(col: Collection): JSONObject {
        val puente = leerMazo(col, MAZO)
        val reg = leerMazo(col, MAZO_REGISTRO)
        val out = JSONObject()
        val plan = puente.optJSONObject("plan")
        if (plan != null) out.put("plan", plan)
        out.put("registro", reg.optJSONArray("registro") ?: puente.optJSONArray("registro") ?: JSONArray())
        out.put("checkins", reg.optJSONArray("checkins") ?: JSONArray())
        out.put(
            "examenes",
            unirExamenes(puente.optJSONArray("examenes"), reg.optJSONArray("examenes"), reg.optJSONArray("examenes_borrados")),
        )
        return out
    }

    /** Lo que el celular tiene escrito en `_Puente::Registro` (solo sus propias claves). Lanza [Danado] si no se puede leer. */
    fun leerRegistro(col: Collection): JSONObject = leerMazo(col, MAZO_REGISTRO)

    /** Único punto de escritura del celular. Lanza [Danado] si lo que hay no se puede leer. */
    fun escribirRegistro(
        col: Collection,
        datos: JSONObject,
    ) = escribirMazo(col, MAZO_REGISTRO, datos)

    private fun unirExamenes(
        pc: JSONArray?,
        celular: JSONArray?,
        borrados: JSONArray?,
    ): JSONArray {
        val quitados = HashSet<String>()
        if (borrados != null) for (k in 0 until borrados.length()) quitados.add(borrados.optString(k))
        val porId = LinkedHashMap<String, JSONObject>()
        for (lista in listOf(pc, celular)) {
            if (lista == null) continue
            for (k in 0 until lista.length()) {
                val ex = lista.optJSONObject(k) ?: continue
                val id = ex.optString("id")
                if (id.isNotEmpty() && id !in quitados) porId[id] = ex
            }
        }
        val out = JSONArray()
        for (ex in porId.values) out.put(ex)
        return out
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
