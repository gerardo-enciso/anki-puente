// SPDX-License-Identifier: GPL-3.0-or-later
// Anki Puente: cálculo de la pantalla de inicio (barra del día, racha, retención, heatmap, riesgo, nivel).

package com.ichi2.anki.puente

import android.content.SharedPreferences
import com.ichi2.anki.libanki.Collection
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

object PuenteDatos {
    private const val DIA = 86400L

    /** Días hacia atrás que se leen del historial (heatmap y racha). */
    private const val VENTANA = 400

    /** Rangos médicos: tarjetas maduras necesarias (intervalo de 21 días o más). */
    private val NIVELES =
        listOf(
            0 to "Ciencias básicas",
            100 to "Externo",
            400 to "Interno",
            1000 to "Serumista",
            2000 to "Residente R1",
            3500 to "Residente R2",
            5000 to "Residente R3",
            8000 to "Especialista",
        )

    private fun fecha(epochSeg: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = TimeZone.getDefault()
        return f.format(java.util.Date(epochSeg * 1000))
    }

    private fun diasHasta(
        iso: String,
        hoyIso: String,
    ): Int {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        val a = f.parse(hoyIso)?.time ?: return 0
        val b = f.parse(iso)?.time ?: return 0
        return ((b - a) / (DIA * 1000)).toInt()
    }

    fun fsrsActivo(col: Collection): Boolean = col.config.get<Boolean>("fsrs") ?: false

    private fun contar(
        col: Collection,
        busqueda: String,
    ): Int =
        try {
            col.findCards(busqueda).size
        } catch (e: Exception) {
            0
        }

    /** Grupo de un mazo: los dos primeros niveles ("Medicina::Neurología"), que es como Gerardo piensa sus cursos. */
    fun grupo(nombre: String): String = nombre.split("::").take(2).joinToString("::")

    fun calcular(
        col: Collection,
        prefs: SharedPreferences,
    ): JSONObject {
        val corte = col.sched.dayCutoff
        val inicioHoy = corte - DIA
        val hoyIdx = col.sched.today
        val hoyIso = fecha(inicioHoy + DIA / 2)
        // Si el JSON de un mazo técnico está dañado no se escribe nada encima: se avisa en pantalla.
        var aviso: String? = null
        val almacen =
            try {
                PuenteAlmacen.leer(col)
            } catch (e: PuenteAlmacen.Danado) {
                aviso = "${e.message}. No guardo nada hasta que se arregle (corre /plan-anki-semanal en la PC)."
                JSONObject()
            }
        val plan = almacen.optJSONObject("plan")

        // ---- Repasos por día (índice 0 = hoy, 1 = ayer, ...)
        val base = inicioHoy - VENTANA * DIA
        val porDia = IntArray(VENTANA + 1)
        col.db
            .query(
                "select (id/1000 - ?)/86400 as d, count() from revlog where id >= ? and type in (0,1,2,3) and ease > 0 group by d",
                base,
                base * 1000,
            ).use { c ->
                while (c.moveToNext()) {
                    val idx = c.getInt(0)
                    if (idx in 0..VENTANA) porDia[VENTANA - idx] = c.getInt(1)
                }
            }
        val hechas = porDia[0]

        // ---- Pendientes de hoy (con límites de los mazos), sin el mazo técnico
        var pendientes = 0
        val raiz = col.sched.deckDueTree(null)
        raiz?.childrenList?.forEach { n ->
            if (n.name != PuenteAlmacen.MAZO) pendientes += n.reviewCount + n.learnCount + n.newCount
        }

        // ---- Meta del día. Con plan: se fija una vez por día y por versión del plan (si el plan llega por sync
        // a mitad del día, se recalcula). Sin plan: es lo que tienes en Anki hoy y se recalcula en cada carga,
        // así nunca se congela un número tomado antes de sincronizar.
        val metas = JSONObject(prefs.getString("metas", "{}") ?: "{}")
        if (!prefs.contains("inicio")) prefs.edit().putInt("inicio", hoyIdx).apply()
        val inicio = prefs.getInt("inicio", hoyIdx)
        val fuente = plan?.optString("generado")?.takeIf { it.isNotEmpty() }
        val claveFuente = "fuente-$hoyIdx"
        var meta = if (fuente != null && prefs.getString(claveFuente, null) == fuente) metas.optInt(hoyIdx.toString(), 0) else 0
        if (meta <= 0) {
            val metaPlan = plan?.optJSONObject("meta")
            val baseMeta = metaPlan?.optInt("base", 0)?.takeIf { it > 0 } ?: (hechas + pendientes)
            var m = baseMeta
            val metaAyer = metas.optInt((hoyIdx - 1).toString(), 0)
            if (metaAyer > 0 && porDia[1] < metaAyer) m += min(metaAyer - porDia[1], baseMeta / 4)
            if (metaPlan != null) {
                val lo = metaPlan.optInt("min", 0)
                val hi = metaPlan.optInt("max", 0)
                if (lo > 0) m = max(m, lo)
                if (hi > 0) m = min(m, hi)
            }
            m = min(m, hechas + pendientes) // no exigir más de lo que hay
            meta = max(m, 1)
            if (pendientes + hechas > 0) {
                metas.put(hoyIdx.toString(), meta)
                prefs.edit().putString("metas", metas.toString()).putString(claveFuente, fuente ?: "").apply()
            }
        }
        val asegurada = hechas * 2 >= meta

        // ---- ETA con el tiempo medio por tarjeta de las últimas 2 semanas
        val msMedio =
            col.db.queryLongScalar(
                "select cast(coalesce(avg(time),8000) as integer) from revlog where id >= ? and type in (0,1,2)",
                (inicioHoy - 14 * DIA) * 1000,
            )
        val restantes = max(0, min(meta - hechas, pendientes))
        val etaMin = ceil(restantes * msMedio / 60000.0).toInt()

        // ---- Racha: cumple con >= 50 % de la meta; si falla, se congela (no suma ni se resetea)
        var racha = 0
        var congelada = false
        for (t in inicio until hoyIdx) {
            val idx = hoyIdx - t
            if (idx > VENTANA) continue
            val h = porDia[idx]
            val m = metas.optInt(t.toString(), 0)
            val ok = if (m > 0) h * 2 >= m else h > 0
            if (ok) racha++
            if (t == hoyIdx - 1) congelada = !ok
        }

        // ---- Registro de adherencia (meta vs. hechas de ayer) para que el plan semanal aprenda de ti.
        // Se escribe una vez por día en la colección y viaja por AnkiWeb a la PC.
        val ayerIso = fecha(inicioHoy - DIA / 2)
        val metaAyer = metas.optInt((hoyIdx - 1).toString(), 0)
        val registro = almacen.optJSONArray("registro") ?: JSONArray()
        val ultimo = if (registro.length() > 0) registro.optJSONObject(registro.length() - 1)?.optString("dia") else null
        if (metaAyer > 0 && ultimo != ayerIso) {
            registro.put(JSONObject().put("dia", ayerIso).put("meta", metaAyer).put("hechas", porDia[1]))
            val recorte = JSONArray()
            for (k in max(0, registro.length() - 90) until registro.length()) recorte.put(registro.get(k))
            almacen.put("registro", recorte)
            if (aviso == null) {
                try {
                    val propio = PuenteAlmacen.leerRegistro(col)
                    propio.put("registro", recorte)
                    PuenteAlmacen.escribirRegistro(col, propio)
                } catch (e: Exception) {
                    // sin registro hoy; no bloquea la pantalla
                }
            }
        }

        // ---- Check-in de un toque: el día en blanco más reciente (últimos 3) que aún no tiene motivo.
        var checkin: JSONObject? = null
        val hechos = almacen.optJSONArray("checkins") ?: JSONArray()
        val respondidos = HashSet<String>()
        for (k in 0 until hechos.length()) respondidos.add(hechos.optJSONObject(k)?.optString("dia") ?: "")
        for (k in 1..3) {
            if (hoyIdx - k < inicio) break
            if (porDia[k] > 0) continue
            val iso = fecha(inicioHoy - k * DIA + DIA / 2)
            if (iso in respondidos) continue
            val cuando = if (k == 1) "ayer" else if (k == 2) "anteayer" else "hace 3 días"
            checkin = JSONObject().put("dia", iso).put("cuando", cuando)
            break
        }

        // ---- Retención real de los últimos 30 días, separada por madurez (21 días)
        val ret = JSONObject()
        col.db
            .query(
                "select coalesce(sum(lastIvl < 21),0), coalesce(sum(lastIvl < 21 and ease > 1),0), coalesce(sum(lastIvl >= 21),0), coalesce(sum(lastIvl >= 21 and ease > 1),0) " +
                    "from revlog where id >= ? and type = 1",
                (inicioHoy - 30 * DIA) * 1000,
            ).use { c ->
                if (c.moveToNext()) {
                    ret.put("joven", JSONObject().put("total", c.getInt(0)).put("ok", c.getInt(1)))
                    ret.put("madura", JSONObject().put("total", c.getInt(2)).put("ok", c.getInt(3)))
                }
            }

        // ---- Heatmap: 371 días (53 semanas)
        val heat = JSONArray()
        for (idx in 370 downTo 0) heat.put(porDia[idx])

        // ---- Exámenes activos
        val examenes = PuenteAlmacen.examenesActivos(almacen, hoyIso)
        for (k in 0 until examenes.length()) {
            val ex = examenes.getJSONObject(k)
            ex.put("dias", diasHasta(ex.optString("fecha"), hoyIso))
        }

        // ---- Riesgo por curso
        val fsrs = fsrsActivo(col)
        val mazos = col.decks.allNamesAndIds(skipEmptyDefault = true, includeFiltered = false)
        val grupos = mazos.map { grupo(it.name) }.filter { it != PuenteAlmacen.MAZO }.distinct()
        val riesgo = mutableListOf<JSONObject>()
        for (g in grupos) {
            val ids = mazos.filter { it.name == g || it.name.startsWith("$g::") }.map { it.id }
            if (ids.isEmpty()) continue
            val lista = ids.joinToString(",")
            val total = col.db.queryScalar("select count() from cards where did in ($lista) and queue >= 0")
            if (total == 0) continue
            val q = "deck:\"" + g.replace("\"", "") + "\""
            val olvido = if (fsrs) contar(col, "$q is:review -is:suspended prop:r<0.7") else 0
            val atrasadas = contar(col, "$q is:review -is:suspended prop:due<-2")
            val ultima =
                col.db.queryLongScalar(
                    "select coalesce(max(r.id),0) from revlog r join cards c on c.id = r.cid where c.did in ($lista)",
                )
            val sinTocar = if (ultima == 0L) -1 else max(0L, (inicioHoy * 1000 - ultima) / (DIA * 1000) + 1).toInt()
            var diasExamen = -1
            for (k in 0 until examenes.length()) {
                val ex = examenes.getJSONObject(k)
                val m = ex.optJSONArray("mazos") ?: continue
                for (z in 0 until m.length()) {
                    val nm = m.optString(z)
                    if (nm == g || g.startsWith("$nm::") || nm.startsWith("$g::")) {
                        val d = ex.optInt("dias")
                        if (diasExamen < 0 || d < diasExamen) diasExamen = d
                    }
                }
            }
            val abandono = if (sinTocar >= 7) min(total, 50) * 0.3 else 0.0
            val baseR = olvido + 0.5 * atrasadas + abandono
            if (baseR <= 0) continue
            val fe = if (diasExamen in 0..30) 1 + (30 - diasExamen) / 10.0 else 1.0
            val fp = 1 + min(max(sinTocar, 0), 60) / 30.0
            riesgo.add(
                JSONObject()
                    .put("grupo", g)
                    .put("olvido", olvido)
                    .put("atrasadas", atrasadas)
                    .put("sinTocar", sinTocar)
                    .put("diasExamen", diasExamen)
                    .put("puntaje", baseR * fe * fp),
            )
        }
        val top = JSONArray()
        riesgo.sortedByDescending { it.getDouble("puntaje") }.take(3).forEach { top.put(it) }

        // ---- Nivel por tarjetas maduras
        val maduras = col.db.queryScalar("select count() from cards where queue >= 0 and type = 2 and ivl >= 21")
        var nivel = 0
        for (k in NIVELES.indices) if (maduras >= NIVELES[k].first) nivel = k
        val sig = NIVELES.getOrNull(nivel + 1)

        return JSONObject()
            .put("hoyIso", hoyIso)
            .put(
                "hoy",
                JSONObject()
                    .put("hechas", hechas)
                    .put("pendientes", pendientes)
                    .put("meta", meta)
                    .put("asegurada", asegurada)
                    .put("etaMin", etaMin),
            ).put("racha", JSONObject().put("dias", racha + if (asegurada) 1 else 0).put("congelada", congelada && !asegurada))
            .put("retencion", ret)
            .put("heatmap", heat)
            .put("examenes", examenes)
            .put("riesgo", top)
            .put("fsrs", fsrs)
            .put("plan", plan ?: JSONObject.NULL)
            .put(
                "nivel",
                JSONObject()
                    .put("nombre", NIVELES[nivel].second)
                    .put("numero", nivel + 1)
                    .put("maduras", maduras)
                    .put("desde", NIVELES[nivel].first)
                    .put("hasta", sig?.first ?: maduras)
                    .put("siguiente", sig?.second ?: JSONObject.NULL)
                    .put("faltan", if (sig != null) sig.first - maduras else 0),
            ).put("cursos", JSONArray(grupos))
            .put("checkin", checkin ?: JSONObject.NULL)
            .put("aviso", aviso ?: JSONObject.NULL)
    }
}
