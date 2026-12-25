// SPDX-License-Identifier: GPL-3.0-or-later
// Anki Puente: cálculo del dashboard (cero rachas, cero deuda, niveles acumulativos, árbol fijo y metas SMART).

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
import kotlin.math.roundToInt

object PuenteDatos {
    private const val DIA = 86400L

    /** Días hacia atrás que se leen del historial (heatmap y actividad). */
    private const val VENTANA = 400

    /** Rangos médicos acumulativos: tarjetas maduras necesarias (intervalo de 21 días o más). */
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

    private data class DeckCount(
        var total: Int = 0,
        var nuevas: Int = 0,
        var aprendiendo: Int = 0,
        var repaso: Int = 0,
        var maduras: Int = 0,
        var suspendidas: Int = 0,
        var atrasadas: Int = 0,
    )

    private fun esquemaPorDefecto(): JSONObject =
        JSONObject()
            .put("inbox", "00_Inbox")
            .put(
                "carriles",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "01_EsSalud")
                            .put("nombre", "EsSalud")
                            .put("icono", "🏥")
                            .put(
                                "areas",
                                JSONArray(
                                    listOf(
                                        "Anatomía", "Cardiología", "Cirugía General", "Dermatología",
                                        "Endocrino", "Gastro", "Gineco", "Hemato", "Infectología",
                                        "Nefrología", "Neumología", "Neuro", "Oftalmología", "Otorrino",
                                        "Pediatría", "Psiquiatría", "Reumatología", "Salud Pública",
                                        "Traumatología", "Urología",
                                    ),
                                ),
                            ),
                    ).put(
                        JSONObject()
                            .put("id", "02_Ayudantia_Psiquiatria")
                            .put("nombre", "Ayudantía Psiquiatría")
                            .put("icono", "🧠")
                            .put(
                                "areas",
                                JSONArray(
                                    listOf(
                                        "Convocatoria", "Psiquiatría Clínica", "Neuropsiquiatría",
                                        "Psicopatología", "Psicofarmacología",
                                    ),
                                ),
                            ),
                    ).put(
                        JSONObject()
                            .put("id", "03_Universidad")
                            .put("nombre", "Universidad")
                            .put("icono", "🎓")
                            .put(
                                "areas",
                                JSONArray(
                                    listOf(
                                        "Cirugía", "Geriatría", "Integración Médica I", "MFR",
                                        "Neurología", "Psiquiatría", "Técnica Operatoria",
                                    ),
                                ),
                            ),
                    ),
            )

    private fun fecha(epochSeg: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = TimeZone.getDefault()
        return f.format(java.util.Date(epochSeg * 1000))
    }

    private fun diasHasta(
        iso: String,
        hoyIso: String,
    ): Int? {
        if (iso.isBlank()) return null
        return try {
            val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            f.timeZone = TimeZone.getTimeZone("UTC")
            val a = f.parse(hoyIso)?.time ?: return null
            val b = f.parse(iso)?.time ?: return null
            ((b - a) / (DIA * 1000)).toInt()
        } catch (e: Exception) {
            null
        }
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

    /** Grupo de un mazo: los dos primeros niveles ("01_EsSalud::Gineco"), alineado con el árbol fijo. */
    fun grupo(nombre: String): String = nombre.split("::").take(2).joinToString("::")

    private fun agregarPrefijo(
        statsPorNombre: Map<String, DeckCount>,
        prefijo: String,
    ): DeckCount {
        val acc = DeckCount()
        if (prefijo.isBlank()) return acc
        for ((dn, st) in statsPorNombre) {
            if (dn == prefijo || dn.startsWith("$prefijo::")) {
                acc.total += st.total
                acc.nuevas += st.nuevas
                acc.aprendiendo += st.aprendiendo
                acc.repaso += st.repaso
                acc.maduras += st.maduras
                acc.suspendidas += st.suspendidas
                acc.atrasadas += st.atrasadas
            }
        }
        return acc
    }

    private fun coberturaPct(c: DeckCount): Int = if (c.total > 0) ((c.total - c.nuevas) * 100.0 / c.total).roundToInt() else 0

    private fun dominioPct(c: DeckCount): Int = if (c.total > 0) (c.maduras * 100.0 / c.total).roundToInt() else 0

    private fun esTecnico(nombre: String): Boolean = nombre == PuenteAlmacen.MAZO || nombre.startsWith("${PuenteAlmacen.MAZO}::")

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
        val esquema = almacen.optJSONObject("esquema") ?: esquemaPorDefecto()
        val inboxName = esquema.optString("inbox", "00_Inbox")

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
        var diasActivosTotal = 0
        var repasosTotal = 0
        val activosRecientes = mutableListOf<Int>()
        var ultimoActivoIdx: Int? = null
        for (i in 0..VENTANA) {
            if (porDia[i] > 0) {
                diasActivosTotal++
                repasosTotal += porDia[i]
                if (ultimoActivoIdx == null) ultimoActivoIdx = i
                if (i < 28) activosRecientes.add(porDia[i])
            }
        }
        val diasEnBlanco = ultimoActivoIdx ?: -1
        val reentrada = diasEnBlanco >= 3
        val capacidadReal =
            if (activosRecientes.size >= 7) {
                val sorted = activosRecientes.sorted()
                max(5, sorted[sorted.size / 2])
            } else {
                15
            }

        // ---- Pendientes de hoy (sin el mazo técnico)
        var pendientes = 0
        val raiz = col.sched.deckDueTree(null)
        raiz?.childrenList?.forEach { n ->
            if (n.name != PuenteAlmacen.MAZO) pendientes += n.reviewCount + n.learnCount + n.newCount
        }

        // ---- Meta del día: CERO DEUDA DE AYER.
        // Arranca limpia cada día desde el plan semanal (en reentrada usa el mínimo suave).
        val metaPlan = plan?.optJSONObject("meta")
        val baseMeta =
            metaPlan?.optInt("base", 0)?.takeIf { it > 0 }
                ?: min(max(10, capacidadReal), max(10, hechas + pendientes))
        var meta =
            if (reentrada) {
                val lo = metaPlan?.optInt("min", 0)?.takeIf { it > 0 } ?: 10
                min(baseMeta, max(10, lo))
            } else {
                baseMeta
            }
        if (metaPlan != null) {
            val lo = metaPlan.optInt("min", 0)
            val hi = metaPlan.optInt("max", 0)
            if (lo > 0) meta = max(meta, lo)
            if (hi > 0) meta = min(meta, hi)
        }
        if (hechas + pendientes > 0) meta = min(meta, hechas + pendientes)
        meta = max(meta, 1)

        // Guardar meta del día solo para el registro histórico (no suma deuda)
        val metasHist = JSONObject(prefs.getString("metas", "{}") ?: "{}")
        if (!prefs.contains("inicio")) prefs.edit().putInt("inicio", hoyIdx).apply()
        val inicio = prefs.getInt("inicio", hoyIdx)
        if (pendientes + hechas > 0) {
            metasHist.put(hoyIdx.toString(), meta)
            prefs.edit().putString("metas", metasHist.toString()).apply()
        }

        // ---- ETA con el tiempo medio por tarjeta de las últimas 2 semanas
        val msMedio =
            col.db.queryLongScalar(
                "select cast(coalesce(avg(time),15000) as integer) from revlog where id >= ? and type in (0,1,2)",
                (inicioHoy - 14 * DIA) * 1000,
            )
        val segMedio = max(3.0, min(60.0, msMedio / 1000.0))
        val restantes = max(0, min(meta - hechas, pendientes))
        val etaMin = ceil(restantes * segMedio / 60.0).toInt()

        // ---- Registro de adherencia de ayer (viaja por AnkiWeb a la PC)
        val ayerIso = fecha(inicioHoy - DIA / 2)
        val metaAyer = metasHist.optInt((hoyIdx - 1).toString(), 0)
        val registro = almacen.optJSONArray("registro") ?: JSONArray()
        val ultimoReg = if (registro.length() > 0) registro.optJSONObject(registro.length() - 1)?.optString("dia") else null
        if (metaAyer > 0 && ultimoReg != ayerIso) {
            registro.put(JSONObject().put("dia", ayerIso).put("meta", metaAyer).put("hechas", porDia[1]))
            val recorte = JSONArray()
            for (k in max(0, registro.length() - 90) until registro.length()) recorte.put(registro.get(k))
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

        // ---- Check-in suave: día en blanco más reciente (últimos 3) sin motivo.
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

        // ---- Exámenes activos (compat)
        val examenes = PuenteAlmacen.examenesActivos(almacen, hoyIso)
        for (k in 0 until examenes.length()) {
            val ex = examenes.getJSONObject(k)
            ex.put("dias", diasHasta(ex.optString("fecha"), hoyIso) ?: 0)
        }

        // ---- Estadísticas por mazo real (una sola pasada SQL)
        val todosMazos = col.decks.allNamesAndIds(skipEmptyDefault = true, includeFiltered = false)
        val idANombre = HashMap<Long, String>()
        for (m in todosMazos) idANombre[m.id] = m.name
        val statsPorNombre = HashMap<String, DeckCount>()
        val dueLimit = hoyIdx - 2
        col.db
            .query(
                "select did, queue, ivl, due from cards",
            ).use { c ->
                while (c.moveToNext()) {
                    val did = c.getLong(0)
                    val dn = idANombre[did] ?: continue
                    if (esTecnico(dn)) continue
                    val queue = c.getInt(1)
                    val ivl = c.getInt(2)
                    val due = c.getInt(3)
                    val st = statsPorNombre.getOrPut(dn) { DeckCount() }
                    if (queue < 0) {
                        st.suspendidas++
                        continue
                    }
                    st.total++
                    when (queue) {
                        0 -> st.nuevas++
                        1, 3 -> st.aprendiendo++
                        2 -> {
                            st.repaso++
                            if (ivl >= 21) st.maduras++
                            if (due < dueLimit) st.atrasadas++
                        }
                    }
                }
            }

        // ---- Árbol fijo de mazos + Auditoría de higiene
        val carrilesCfg = esquema.optJSONArray("carriles") ?: JSONArray()
        val carrilesIds = HashSet<String>()
        val arbolJson = JSONArray()
        val nombresExistentes = todosMazos.map { it.name }.toSet()

        for (i in 0 until carrilesCfg.length()) {
            val cObj = carrilesCfg.optJSONObject(i) ?: continue
            val cid = cObj.optString("id")
            if (cid.isEmpty()) continue
            carrilesIds.add(cid)
            val catAreas = mutableListOf<String>()
            val arrA = cObj.optJSONArray("areas") ?: JSONArray()
            for (j in 0 until arrA.length()) catAreas.add(arrA.optString(j))
            val extraAreas = sortedSetOf<String>()
            for (dn in nombresExistentes) {
                if (dn.startsWith("$cid::")) {
                    val p = dn.split("::")
                    if (p.size >= 2 && p[1] !in catAreas) extraAreas.add(p[1])
                }
            }
            val areasJson = JSONArray()
            for (area in catAreas + extraAreas) {
                val areaPath = "$cid::$area"
                val temasJson = JSONArray()
                for (dn in nombresExistentes.sorted()) {
                    if (dn.startsWith("$areaPath::") && dn.substringAfter("$areaPath::").indexOf("::") < 0) {
                        val tst = agregarPrefijo(statsPorNombre, dn)
                        if (tst.total > 0 || tst.suspendidas > 0) {
                            temasJson.put(
                                JSONObject()
                                    .put("nombre", dn.substringAfter("$areaPath::"))
                                    .put("mazo", dn)
                                    .put("total", tst.total)
                                    .put("nuevas", tst.nuevas)
                                    .put("aprendiendo", tst.aprendiendo)
                                    .put("repaso", tst.repaso)
                                    .put("maduras", tst.maduras)
                                    .put("atrasadas", tst.atrasadas)
                                    .put("coberturaPct", coberturaPct(tst))
                                    .put("dominioPct", dominioPct(tst)),
                            )
                        }
                    }
                }
                val ast = agregarPrefijo(statsPorNombre, areaPath)
                areasJson.put(
                    JSONObject()
                        .put("nombre", area)
                        .put("mazo", areaPath)
                        .put("activa", ast.total > 0 || temasJson.length() > 0)
                        .put("total", ast.total)
                        .put("nuevas", ast.nuevas)
                        .put("aprendiendo", ast.aprendiendo)
                        .put("repaso", ast.repaso)
                        .put("maduras", ast.maduras)
                        .put("atrasadas", ast.atrasadas)
                        .put("coberturaPct", coberturaPct(ast))
                        .put("dominioPct", dominioPct(ast))
                        .put("temas", temasJson),
                )
            }
            val cst = agregarPrefijo(statsPorNombre, cid)
            arbolJson.put(
                JSONObject()
                    .put("id", cid)
                    .put("nombre", cObj.optString("nombre", cid))
                    .put("icono", cObj.optString("icono", "📁"))
                    .put("total", cst.total)
                    .put("nuevas", cst.nuevas)
                    .put("aprendiendo", cst.aprendiendo)
                    .put("repaso", cst.repaso)
                    .put("maduras", cst.maduras)
                    .put("atrasadas", cst.atrasadas)
                    .put("coberturaPct", coberturaPct(cst))
                    .put("dominioPct", dominioPct(cst))
                    .put("areas", areasJson),
            )
        }

        val inboxCount = agregarPrefijo(statsPorNombre, inboxName).total
        val fueraDeNorma = JSONArray()
        val vaciosLegacy = JSONArray()
        for (dn in nombresExistentes.sorted()) {
            if (esTecnico(dn) || dn == inboxName || dn.startsWith("$inboxName::")) continue
            if (carrilesIds.any { dn == it || dn.startsWith("$it::") }) continue
            val st = statsPorNombre[dn] ?: DeckCount()
            if (st.total > 0) {
                fueraDeNorma.put(
                    JSONObject().put("mazo", dn).put("activas", st.total).put("suspendidas", st.suspendidas),
                )
            } else if (dn != "Predeterminado") {
                val tieneHijoActivo = nombresExistentes.any { it.startsWith("$dn::") && (statsPorNombre[it]?.total ?: 0) > 0 }
                if (!tieneHijoActivo) {
                    vaciosLegacy.put(JSONObject().put("mazo", dn).put("suspendidas", st.suspendidas))
                }
            }
        }
        val higiene =
            JSONObject()
                .put("inboxCount", inboxCount)
                .put("inboxMazo", inboxName)
                .put("fueraDeNorma", fueraDeNorma)
                .put("vaciosLegacy", vaciosLegacy)
                .put("limpio", inboxCount == 0 && fueraDeNorma.length() == 0)

        // ---- Metas SMART enriquecidas en vivo
        val metasIn = almacen.optJSONArray("metas") ?: JSONArray()
        val metasOut = JSONArray()
        for (k in 0 until metasIn.length()) {
            val m = metasIn.optJSONObject(k) ?: continue
            val mazo = m.optString("mazo")
            val st = agregarPrefijo(statsPorNombre, mazo)
            val cobObj = m.optInt("cobertura_obj", 90).coerceIn(1, 100)
            val domObj = m.optInt("dominio_obj", 80).coerceIn(1, 100)
            val fechaObj = m.optString("fecha_objetivo")
            val diasRest = diasHasta(fechaObj, hoyIso)
            val targetVistas = (st.total * cobObj / 100.0).roundToInt()
            val faltanVistas = max(0, targetVistas - (st.total - st.nuevas))
            val nuevasDia =
                when {
                    diasRest != null && diasRest > 0 -> ((faltanVistas * 10.0) / diasRest).roundToInt() / 10.0
                    faltanVistas > 0 -> faltanVistas.toDouble()
                    else -> 0.0
                }
            val minDia = ((nuevasDia * 2.2 * segMedio) / 6.0).roundToInt() / 10.0
            val cobPct = coberturaPct(st)
            val domPct = dominioPct(st)
            val viab =
                when {
                    st.total == 0 -> "nd"
                    faltanVistas == 0 && domPct >= domObj -> "ok"
                    diasRest != null && diasRest <= 0 -> "bad"
                    nuevasDia <= max(10.0, capacidadReal * 0.5) -> "ok"
                    nuevasDia <= max(20.0, capacidadReal.toDouble()) -> "warn"
                    else -> "bad"
                }
            metasOut.put(
                JSONObject(m.toString())
                    .put("cobertura_obj", cobObj)
                    .put("dominio_obj", domObj)
                    .put("total", st.total)
                    .put("nuevas", st.nuevas)
                    .put("maduras", st.maduras)
                    .put("faltanVistas", faltanVistas)
                    .put("coberturaPct", cobPct)
                    .put("dominioPct", domPct)
                    .put("dias", diasRest ?: JSONObject.NULL)
                    .put("nuevasDia", nuevasDia)
                    .put("minDia", minDia)
                    .put("viabilidad", viab),
            )
        }

        // ---- Riesgo por curso (Top 3 áreas activas)
        val fsrs = fsrsActivo(col)
        val grupos =
            todosMazos
                .map { grupo(it.name) }
                .filter { !esTecnico(it) && it != "Predeterminado" && (it.contains("::") || it !in carrilesIds) }
                .distinct()
        val riesgo = mutableListOf<JSONObject>()
        for (g in grupos) {
            val ids = todosMazos.filter { it.name == g || it.name.startsWith("$g::") }.map { it.id }
            if (ids.isEmpty()) continue
            val lista = ids.joinToString(",")
            val total = col.db.queryScalar("select count() from cards where did in ($lista) and queue >= 0")
            if (total == 0) continue
            val q = "deck:\"" + g.replace("\"", "") + "\""
            val olvido = if (fsrs) contar(col, "$q is:review -is:suspended prop:r<0.7") else 0
            val atrasadas = contar(col, "$q is:review -is:suspended prop:due<-2")
            val aprendiendo = agregarPrefijo(statsPorNombre, g).aprendiendo
            val ultima =
                col.db.queryLongScalar(
                    "select coalesce(max(r.id),0) from revlog r join cards c on c.id = r.cid where c.did in ($lista)",
                )
            val sinTocar = if (ultima == 0L) -1 else max(0L, (inicioHoy * 1000 - ultima) / (DIA * 1000) + 1).toInt()
            var diasMeta = -1
            for (k in 0 until metasOut.length()) {
                val mt = metasOut.getJSONObject(k)
                val mm = mt.optString("mazo")
                if (mm.isNotEmpty() && (mm == g || g.startsWith("$mm::") || mm.startsWith("$g::"))) {
                    if (!mt.isNull("dias")) {
                        val d = mt.optInt("dias")
                        if (d >= 0 && (diasMeta < 0 || d < diasMeta)) diasMeta = d
                    }
                }
            }
            val abandono = if (sinTocar >= 7) min(total, 50) * 0.25 else 0.0
            val baseR = olvido + 0.5 * atrasadas + 0.8 * aprendiendo + abandono
            if (baseR <= 0) continue
            val fe = if (diasMeta in 0..45) 1 + (45 - diasMeta) / 30.0 else 1.0
            riesgo.add(
                JSONObject()
                    .put("grupo", g)
                    .put("olvido", olvido)
                    .put("atrasadas", atrasadas)
                    .put("aprendiendo", aprendiendo)
                    .put("sinTocar", sinTocar)
                    .put("diasMeta", diasMeta)
                    .put("puntaje", baseR * fe),
            )
        }
        val top = JSONArray()
        riesgo.sortedByDescending { it.getDouble("puntaje") }.take(3).forEach { top.put(it) }

        // ---- Nivel médico acumulativo (tarjetas maduras)
        val maduras = col.db.queryScalar("select count() from cards where queue >= 0 and type = 2 and ivl >= 21")
        var nivel = 0
        for (k in NIVELES.indices) if (maduras >= NIVELES[k].first) nivel = k
        val sig = NIVELES.getOrNull(nivel + 1)

        val mazosSugeridos = LinkedHashSet<String>()
        for (i in 0 until carrilesCfg.length()) {
            val cid = carrilesCfg.optJSONObject(i)?.optString("id") ?: continue
            if (cid.isNotEmpty()) mazosSugeridos.add(cid)
        }
        for (dn in nombresExistentes.sorted()) {
            if (!esTecnico(dn) && dn != "Predeterminado" && agregarPrefijo(statsPorNombre, dn).total > 0) {
                mazosSugeridos.add(dn)
            }
        }

        return JSONObject()
            .put("version", 2)
            .put("hoyIso", hoyIso)
            .put(
                "hoy",
                JSONObject()
                    .put("hechas", hechas)
                    .put("pendientes", pendientes)
                    .put("meta", meta)
                    .put("etaMin", etaMin)
                    .put("reentrada", reentrada)
                    .put("diasEnBlanco", diasEnBlanco),
            ).put("diasActivosTotal", diasActivosTotal)
            .put("repasosTotal", repasosTotal)
            .put("capacidadReal", capacidadReal)
            .put("segMedio", (segMedio * 10).roundToInt() / 10.0)
            .put("retencion", ret)
            .put("heatmap", heat)
            .put("examenes", examenes)
            .put("metas", metasOut)
            .put("arbol", arbolJson)
            .put("higiene", higiene)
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
            ).put("cursos", JSONArray(mazosSugeridos.toList()))
            .put("checkin", checkin ?: JSONObject.NULL)
            .put("aviso", aviso ?: JSONObject.NULL)
    }
}
