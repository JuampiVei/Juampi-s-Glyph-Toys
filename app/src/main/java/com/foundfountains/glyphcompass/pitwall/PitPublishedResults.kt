package com.foundfountains.glyphcompass.pitwall

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.jsoup.Jsoup
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Url

private const val RESULTS_ORIGIN = "https://www.formula1.com"
private const val MAX_PAGE_BYTES = 4_000_000L

private interface F1ResultsPages {
    @GET suspend fun get(@Url url: String): ResponseBody
}

private val resultsPages = Retrofit.Builder().baseUrl("$RESULTS_ORIGIN/")
    .client(OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.body?.source()?.request(MAX_PAGE_BYTES + 1) == true) {
                response.close()
                throw java.io.IOException("F1 results page exceeds size limit")
            }
            response
        }.build())
    .build().create(F1ResultsPages::class.java)

internal class F1PublishedResults(
    private val get: suspend (String) -> String = { resultsPages.get(it).use(ResponseBody::string) },
    private val venue: suspend (Window) -> List<String> = { Jolpica().venue(it) }
) {
    suspend fun classification(window: Window): SessionResult? = withContext(Dispatchers.Default) {
        val names = venue(window)
        if (names.isEmpty()) return@withContext null
        val prefix = "/en/results/${window.season}/races"
        val meeting = publishedMeetingPath(get(RESULTS_ORIGIN + prefix), window.season, names)
            ?: return@withContext null
        val page = when (window.kind) {
            RaceKind.FP1 -> "practice/1"
            RaceKind.FP2 -> "practice/2"
            RaceKind.FP3 -> "practice/3"
            RaceKind.SPRINT_QUALIFYING -> "sprint-qualifying"
            RaceKind.QUALIFYING -> "qualifying"
            RaceKind.SPRINT -> "sprint-results"
            RaceKind.RACE -> "race-result"
        }
        val html = try { get("$RESULTS_ORIGIN$meeting/$page") }
        catch (e: HttpException) { if (e.code() == 404) return@withContext null else throw e }
        val drivers = publishedDrivers(html)
        drivers.takeIf { it.any { driver -> driver.position != null } }?.let { SessionResult(window, it) }
    }
}

private fun venueSlug(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFD)
    .replace(Regex("\\p{M}"), "").lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')

internal fun publishedMeetingPath(html: String, season: Int, names: List<String>): String? {
    val racePath = Regex("(/en/results/$season/races/[0-9]+/([a-z0-9-]+))/race-result")
    val meetings = Jsoup.parse(html).select("a[href]").mapNotNull { racePath.matchEntire(it.attr("href")) }
        .map { it.groupValues[2] to it.groupValues[1] }.distinct()
    val aliases = mapOf("australian" to "australia", "chinese" to "china", "japanese" to "japan",
        "canadian" to "canada", "austrian" to "austria", "british" to "great-britain", "uk" to "great-britain",
        "belgian" to "belgium", "hungarian" to "hungary", "dutch" to "netherlands", "italian" to "italy",
        "mexico-city" to "mexico", "brazilian" to "brazil", "sao-paulo" to "brazil",
        "barcelona" to "barcelona-catalunya", "spanish" to "spain", "madrid" to "spain",
        "bahrain-grand-prix-in-malaysia" to "bahrain")
    for (name in names) {
        val slug = venueSlug(name)
        val matches = meetings.filter { it.first == (aliases[slug] ?: slug) }
        if (matches.isNotEmpty()) return matches.singleOrNull()?.second
    }
    return null
}

internal fun publishedDrivers(html: String): List<Driver> {
    for (table in Jsoup.parse(html).select("table")) {
        val header = table.select("thead th").map { it.text().trim().lowercase(Locale.ROOT) }
        val rank = header.indexOfFirst { it == "pos." || it == "pos" }
        val number = header.indexOfFirst { it == "no." || it == "no" }
        val driver = header.indexOf("driver")
        if (minOf(rank, number, driver) < 0) continue
        return table.select("tbody tr").mapNotNull { row ->
            val cells = row.select("td")
            val n = cells.getOrNull(number)?.text()?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val person = cells.getOrNull(driver) ?: return@mapNotNull null
            val id = stableName(person.getElementsByClass("max-lg:hidden").first()?.text(),
                person.getElementsByClass("max-md:hidden").first()?.text()) ?: return@mapNotNull null
            val code = person.getElementsByClass("md:hidden").first()?.text()?.takeIf { it.matches(Regex("[A-Z]{3}")) }
            Driver(id, code, n, cells.getOrNull(rank)?.text()?.toIntOrNull()?.takeIf { it > 0 })
        }.distinctBy { it.number }.sortedBy { it.position ?: Int.MAX_VALUE }.take(30)
    }
    return emptyList()
}
