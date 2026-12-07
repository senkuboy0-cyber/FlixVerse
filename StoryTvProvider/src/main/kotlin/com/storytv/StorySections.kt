package com.storytv

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

// ===================== Home page sections =====================
// key = "group|sectionId". The API gives no section names, so the titles
// below describe each feed's content (language / genre).
object StorySections {
    data class S(val key: String, val title: String, val label: String, val isDefault: Boolean = false)

    /** User's state for one section (order is the list order). name = custom title (non-default only). */
    data class State(val key: String, var enabled: Boolean, var name: String? = null)

    var sharedPref: android.content.SharedPreferences? = null

    private const val PREF_KEY = "storytv_sections_v1"
    private val mapper = jacksonObjectMapper()

    // Always listed first, enabled by default, title can't be changed.
    // Endless feeds are preferred: they keep producing page 2, 3, ...
    val DEFAULTS = listOf(
        S("Featured|575", "Recommended", "Featured · App recommendations", true),
        S("Featured|3", "For You", "Featured · Endless personalized feed", true),
        S("Featured|19", "Top Dramas", "Featured · Endless top picks", true),
        S("Featured|44", "Hit Dramas", "Featured · Endless hit mix", true),
        S("Featured|46", "Editor's Mix", "Featured · Endless curated mix", true),
        S("Featured|92", "Discover More", "Featured · Endless discovery feed", true),
        S("Featured|96", "Hidden Gems", "Featured · Endless mixed picks", true),
        S("Featured|45", "Family Drama", "Featured · Endless family drama feed", true),
        S("Featured|1", "Trending Dramas", "Featured · Currently trending", true),
        S("Featured|7", "New Releases", "Featured · Latest additions", true),
        S("Featured|8", "Popular Shows", "Featured · Most watched", true),
        S("Featured|17", "Romance Picks", "Featured · Romance flavored mix", true),
    )

    // Tamil language feeds.
    private val TAMIL = listOf(
        63, 72, 73, 74, 75, 76, 594, 595,
    )

    // Telugu language feeds.
    private val TELUGU = listOf(
        53, 55, 100, 583, 584, 587, 565, 566, 569, 570, 586, 589, 591, 592,
    )

    // Sections whose content clearly matches one genre.
    private val GENRE = listOf(
        25 to "Crime & Mafia",
        41 to "Contract Marriage",
        50 to "Romantic Comedy",
        77 to "Romantic Comedy 2",
        56 to "Strong Female Lead",
    )

    // Every other working feed: mixed randomized rows.
    private val MORE = listOf(
        6, 18, 23, 34, 35, 36, 37, 39, 40, 43, 47, 48, 49, 54, 58, 59, 60, 64, 79, 80, 81,
        83, 84, 85, 86, 87, 88, 89, 90, 91, 93, 94, 95, 97, 99,
        561, 562, 563, 564, 567, 568, 571, 572, 573, 574, 576, 577, 578, 579, 580,
        581, 582, 585, 588, 590, 593, 596, 597, 598, 599, 600, 601, 602, 603,
        639,
    )

    val ALL: List<S> = DEFAULTS + TAMIL.mapIndexed { i, id ->
        S("Tamil|$id", if (i == 0) "Tamil Dramas" else "Tamil Dramas ${i + 1}", "Tamil · Feed $id")
    } + TELUGU.mapIndexed { i, id ->
        S("Telugu|$id", if (i == 0) "Telugu Dramas" else "Telugu Dramas ${i + 1}", "Telugu · Feed $id")
    } + GENRE.map { (id, name) -> S("Genre|$id", name, "Genre · Feed $id") } +
        MORE.mapIndexed { i, id -> S("More|$id", "More Dramas ${i + 1}", "More · Feed $id") }

    private val byKey = ALL.associateBy { it.key }

    /** Chip names shown above the section list, in catalog order. */
    val GROUPS = ALL.map { it.key.substringBefore("|") }.distinct()

    fun groupLabel(group: String): String = when (group) {
        "Featured" -> "Featured"
        "Tamil" -> "Tamil"
        "Telugu" -> "Telugu"
        "Genre" -> "Genre"
        "More" -> "More"
        else -> group
    }

    fun find(key: String): S? = byKey[key]

    private fun defaultState(): List<State> = ALL.map { State(it.key, it.isDefault) }

    /** Saved order + flags; unknown keys dropped, new catalog entries appended. */
    fun load(): MutableList<State> {
        val raw = sharedPref?.getString(PREF_KEY, null) ?: return defaultState().toMutableList()
        val saved = try {
            mapper.readTree(raw).mapNotNull { n ->
                val key = n["k"]?.asText() ?: return@mapNotNull null
                val s = byKey[key] ?: return@mapNotNull null
                val name = n["n"]?.asText()?.trim()?.takeIf { it.isNotEmpty() && !s.isDefault }
                State(key, n["e"]?.asBoolean() ?: false, name)
            }.distinctBy { it.key }.toMutableList()
        } catch (_: Exception) {
            return defaultState().toMutableList()
        }
        val have = saved.map { it.key }.toSet()
        ALL.filter { it.key !in have }.forEach { saved.add(State(it.key, it.isDefault)) }
        return saved
    }

    fun save(list: List<State>) {
        val arr = list.map { st ->
            val m = mutableMapOf<String, Any>("k" to st.key, "e" to st.enabled)
            st.name?.trim()?.takeIf { it.isNotEmpty() && find(st.key)?.isDefault == false }?.let { m["n"] = it }
            m
        }
        sharedPref?.edit()?.putString(PREF_KEY, mapper.writeValueAsString(arr))?.apply()
    }

    fun reset() {
        sharedPref?.edit()?.remove(PREF_KEY)?.apply()
    }

    fun titleOf(st: State): String {
        val s = find(st.key) ?: return st.key
        return if (s.isDefault) s.title else st.name?.takeIf { it.isNotBlank() } ?: s.title
    }

    /** (data, name) pairs for mainPageOf, in the user's order. */
    fun mainPage(): List<Pair<String, String>> {
        val used = mutableSetOf<String>()
        val list = load().filter { it.enabled }.map { st ->
            var name = titleOf(st)
            var i = 2
            while (!used.add(name.lowercase())) name = "${titleOf(st)} ($i)".also { i++ }
            st.key to name
        }
        return list.ifEmpty { DEFAULTS.map { it.key to it.title } }
    }
}
