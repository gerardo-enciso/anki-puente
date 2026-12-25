// SPDX-License-Identifier: GPL-3.0-or-later
// Anki Puente: pantalla de inicio. La interfaz es HTML local (assets/puente/index.html) y los datos salen de la colección.

package com.ichi2.anki.puente

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import anki.decks.Deck.Filtered.SearchTerm.Order
import anki.decks.DeckKt.FilteredKt.searchTerm
import anki.decks.DeckKt.filtered
import anki.decks.filteredDeckForUpdate
import com.ichi2.anki.CollectionManager.withCol
import com.ichi2.anki.Reviewer
import com.ichi2.anki.common.utils.android.showThemedToast
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

class PuenteActivity : AppCompatActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Puente(), "Puente")
        setContentView(web)
        web.loadUrl("file:///android_asset/puente/index.html")
    }

    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.cargar && cargar()", null)
    }

    private val prefs by lazy { getSharedPreferences("puente", Context.MODE_PRIVATE) }

    private fun error(e: Exception): String {
        Timber.w(e, "Anki Puente")
        return JSONObject().put("error", e.message ?: e.toString()).toString()
    }

    /** Puente JavaScript ↔ colección. Corre en un hilo del WebView, nunca en el hilo de la interfaz. */
    inner class Puente {
        @JavascriptInterface
        fun datos(): String =
            try {
                runBlocking { withCol { PuenteDatos.calcular(this, prefs) } }.toString()
            } catch (e: Exception) {
                error(e)
            }

        /** Vuelve a la lista de mazos (para empezar el repaso normal). */
        @JavascriptInterface
        fun irAMazos() {
            runOnUiThread { finish() }
        }

        /** Selecciona un mazo por nombre y abre directamente el repaso. */
        @JavascriptInterface
        fun estudiarMazo(nombreMazo: String): String =
            try {
                val ok =
                    runBlocking {
                        withCol {
                            val did = decks.idForName(nombreMazo) ?: return@withCol false
                            decks.select(did)
                            true
                        }
                    }
                if (!ok) return JSONObject().put("error", "No existe el mazo: $nombreMazo").toString()
                runOnUiThread { startActivity(Reviewer.getIntent(this@PuenteActivity)) }
                JSONObject().put("ok", true).toString()
            } catch (e: Exception) {
                error(e)
            }

        /** Arma el mazo filtrado de rescate de un curso y abre el repaso. */
        @JavascriptInterface
        fun rescatar(grupo: String): String =
            try {
                val n =
                    runBlocking {
                        withCol {
                            val fsrs = PuenteDatos.fsrsActivo(this)
                            val q = "deck:\"" + grupo.replace("\"", "") + "\""
                            val busqueda =
                                if (fsrs) {
                                    "$q -is:suspended is:review (prop:r<0.7 OR prop:due<-2)"
                                } else {
                                    "$q -is:suspended is:review prop:due<-2"
                                }
                            val nombre = "⚠️ Rescate · " + grupo.substringAfterLast("::")
                            val existente = decks.idForName(nombre) ?: 0L
                            val actual = sched.getOrCreateFilteredDeck(existente)
                            val nuevo =
                                filteredDeckForUpdate {
                                    id = actual.id
                                    name = nombre
                                    allowEmpty = false
                                    config =
                                        filtered {
                                            reschedule = true
                                            searchTerms.add(
                                                searchTerm {
                                                    search = busqueda
                                                    limit = 100
                                                    order = if (fsrs) Order.RETRIEVABILITY_ASCENDING else Order.RELATIVE_OVERDUENESS
                                                },
                                            )
                                        }
                                }
                            val did = sched.addOrUpdateFilteredDeck(nuevo).id
                            decks.select(did)
                            findCards("deck:\"$nombre\"").size
                        }
                    }
                runOnUiThread { startActivity(Reviewer.getIntent(this@PuenteActivity)) }
                JSONObject().put("ok", true).put("tarjetas", n).toString()
            } catch (e: Exception) {
                error(e)
            }

        /**
         * Agrega, edita o borra (`borrar: true`) una meta SMART en `_Puente::Registro`.
         * Campos: {"id","tipo":"macro|tactica","titulo","mazo","cobertura_obj","dominio_obj","prioridad","fecha_objetivo"}.
         */
        @JavascriptInterface
        fun guardarMeta(json: String): String =
            try {
                val meta = JSONObject(json)
                val id = meta.optString("id").trim()
                if (id.isEmpty()) throw IllegalArgumentException("Falta id de la meta")
                runBlocking {
                    withCol {
                        val propio = PuenteAlmacen.leerRegistro(this)
                        val lista = propio.optJSONArray("metas") ?: JSONArray()
                        val nuevas = JSONArray()
                        for (k in 0 until lista.length()) {
                            val p = lista.optJSONObject(k) ?: continue
                            if (p.optString("id") != id) nuevas.put(p)
                        }
                        val borradas = propio.optJSONArray("metas_borradas") ?: JSONArray()
                        val setBorradas = LinkedHashSet<String>()
                        for (k in 0 until borradas.length()) setBorradas.add(borradas.optString(k))
                        if (meta.optBoolean("borrar")) {
                            setBorradas.add(id)
                        } else {
                            setBorradas.remove(id)
                            val limpia =
                                JSONObject()
                                    .put("id", id)
                                    .put("tipo", if (meta.optString("tipo") == "macro") "macro" else "tactica")
                                    .put("titulo", meta.optString("titulo").trim().ifEmpty { "Meta" })
                                    .put("mazo", meta.optString("mazo").trim())
                                    .put("cobertura_obj", meta.optInt("cobertura_obj", 90).coerceIn(1, 100))
                                    .put("dominio_obj", meta.optInt("dominio_obj", 80).coerceIn(1, 100))
                                    .put("prioridad", meta.optString("prioridad", "alta"))
                                    .put("fecha_objetivo", meta.optString("fecha_objetivo").trim())
                            nuevas.put(limpia)
                        }
                        propio.put("metas", nuevas)
                        propio.put("metas_borradas", JSONArray(setBorradas.toList()))
                        PuenteAlmacen.escribirRegistro(this, propio)
                    }
                }
                JSONObject().put("ok", true).toString()
            } catch (e: Exception) {
                error(e)
            }

        /** Compatibilidad legacy para exámenes desde versiones anteriores. */
        @JavascriptInterface
        fun guardarExamen(json: String): String =
            try {
                val ex = JSONObject(json)
                runBlocking {
                    withCol {
                        val propio = PuenteAlmacen.leerRegistro(this)
                        val lista = propio.optJSONArray("examenes") ?: JSONArray()
                        val nuevos = JSONArray()
                        for (k in 0 until lista.length()) {
                            val p = lista.optJSONObject(k) ?: continue
                            if (p.optString("id") != ex.optString("id")) nuevos.put(p.apply { remove("dias") })
                        }
                        val borrados = propio.optJSONArray("examenes_borrados") ?: JSONArray()
                        if (ex.optBoolean("borrar")) {
                            borrados.put(ex.optString("id"))
                        } else {
                            nuevos.put(ex)
                        }
                        propio.put("examenes", nuevos)
                        propio.put("examenes_borrados", borrados)
                        PuenteAlmacen.escribirRegistro(this, propio)
                    }
                }
                JSONObject().put("ok", true).toString()
            } catch (e: Exception) {
                error(e)
            }

        /** Check-in de un toque: por qué un día quedó en blanco. */
        @JavascriptInterface
        fun checkin(
            dia: String,
            motivo: String,
        ): String =
            try {
                if (motivo !in MOTIVOS) throw IllegalArgumentException("Motivo desconocido: $motivo")
                runBlocking {
                    withCol {
                        val propio = PuenteAlmacen.leerRegistro(this)
                        val lista = propio.optJSONArray("checkins") ?: JSONArray()
                        val nuevos = JSONArray()
                        for (k in 0 until lista.length()) {
                            val p = lista.optJSONObject(k) ?: continue
                            if (p.optString("dia") != dia) nuevos.put(p)
                        }
                        nuevos.put(JSONObject().put("dia", dia).put("motivo", motivo))
                        val recorte = JSONArray()
                        for (k in maxOf(0, nuevos.length() - 60) until nuevos.length()) recorte.put(nuevos.get(k))
                        propio.put("checkins", recorte)
                        PuenteAlmacen.escribirRegistro(this, propio)
                    }
                }
                JSONObject().put("ok", true).toString()
            } catch (e: Exception) {
                error(e)
            }

        @JavascriptInterface
        fun aviso(texto: String) {
            runOnUiThread { showThemedToast(this@PuenteActivity, texto, true) }
        }
    }

    companion object {
        private val MOTIVOS = setOf("cansado", "sin_tiempo", "pendientes", "olvido", "omitir")

        /** Se muestra una vez por arranque de la app, al abrir la lista de mazos. */
        var mostrado = false

        fun intent(context: Context) = Intent(context, PuenteActivity::class.java)
    }
}
