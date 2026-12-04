package com.netmirror

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

// ===================== Home page sections =====================
// key = "h|<home rail title>" (rail of /api/native/home) or "m|<movie rail key>" /
// "t|<tv rail key>" (rails of /api/native/browse-home). The five DEFAULTS are the
// fixed home page rows; everything else can be shown, hidden, reordered and
// renamed from the plugin settings, exactly like the Castle extension.
object NetMirrorSections {
    data class S(val key: String, val title: String, val label: String, val isDefault: Boolean = false)

    /** User's state for one section (order is the list order). name = custom title (non-default only). */
    data class State(val key: String, var enabled: Boolean, var name: String? = null)

    var sharedPref: android.content.SharedPreferences? = null

    private const val PREF_KEY = "netmirror_sections_v1"
    private val mapper = jacksonObjectMapper()

    // Fixed home page rows: always listed first, enabled by default, title can't be changed.
    val DEFAULTS = listOf(
        S("m|new", "New Releases", "Movies · New Releases", true),
        S("m|india", "Bollywood & Indian Movies", "Movies · Bollywood & Indian Movies", true),
        S("m|us", "Hollywood", "Movies · Hollywood", true),
        S("m|romance", "Romance", "Movies · Romance", true),
        S("h|K-Drama", "K-Drama", "Home · K-Drama", true),
    )

    // Every other rail of the three home endpoints, disabled by default.
    val CATALOG = listOf(
        // Rails of /api/native/home
        S("h|🔥 Top 10 Today", "Top 10 Today", "Home · Top 10 Today"),
        S("h|Popular Series", "Popular Series", "Home · Popular Series"),
        S("h|Popular Movie", "Popular Movie", "Home · Popular Movie"),
        S("h|Nollywood Movie", "Nollywood Movie", "Home · Nollywood Movie"),
        S("h|Adult Animation", "Adult Animation", "Home · Adult Animation"),
        S("h|Epic Fantasy", "Epic Fantasy", "Home · Epic Fantasy"),
        S("h|Comedy", "Comedy", "Home · Comedy"),
        S("h|Teen Romance", "Teen Romance", "Home · Teen Romance"),
        S("h|🔔🎄Christmas Movies 2026", "Christmas Movies 2026", "Home · Christmas Movies 2026"),
        S("h|Superhero Series", "Superhero Series", "Home · Superhero Series"),
        S("h|BL Story", "BL Story", "Home · BL Story"),
        S("h|Bet+", "Bet+", "Home · Bet+"),
        S("h|Action&Thriller", "Action & Thriller", "Home · Action & Thriller"),
        S("h|Gangster", "Gangster", "Home · Gangster"),
        S("h|Teen Fantasy", "Teen Fantasy", "Home · Teen Fantasy"),
        S("h|Coming Soon", "Coming Soon", "Home · Coming Soon"),
        S("h|C-Drama", "C-Drama", "Home · C-Drama"),
        S("h|Anime[English Dubbed]", "Anime (English Dubbed)", "Home · Anime (English Dubbed)"),
        S("h|Action Movies", "Action Movies", "Home · Action Movies"),
        S("h|New Releases 2026", "New Releases 2026", "Home · New Releases 2026"),
        S("h|Hot Returnings 2026", "Hot Returnings 2026", "Home · Hot Returnings 2026"),
        S("h|Horror Movies", "Horror Movies", "Home · Horror Movies"),
        S("h|💓Romance 💓", "Romance (Home)", "Home · Romance"),
        S("h|Trending Short Drama", "Trending Short Drama", "Home · Trending Short Drama"),
        S("h|Must-watch Black Shows", "Must-watch Black Shows", "Home · Must-watch Black Shows"),
        // Rails of /api/native/browse-home?type=movie
        S("m|popular", "Popular Movies", "Movies · Popular Movies"),
        S("m|korea", "Korean Movies", "Movies · Korean Movies"),
        S("m|action", "Action Movies", "Movies · Action Movies"),
        S("m|comedy", "Comedies", "Movies · Comedies"),
        S("m|thriller", "Thrillers", "Movies · Thrillers"),
        S("m|crime", "Crime Movies", "Movies · Crime Movies"),
        S("m|drama", "Dramas", "Movies · Dramas"),
        S("m|horror", "Horror", "Movies · Horror"),
        S("m|scifi", "Sci-Fi & Fantasy", "Movies · Sci-Fi & Fantasy"),
        S("m|anime", "Animation", "Movies · Animation"),
        S("m|japan", "Japanese Movies", "Movies · Japanese Movies"),
        // Rails of /api/native/browse-home?type=tv
        S("t|popular", "Popular TV Shows", "TV · Popular TV Shows"),
        S("t|new", "New Episodes & Shows", "TV · New Episodes & Shows"),
        S("t|india", "Indian TV Shows", "TV · Indian TV Shows"),
        S("t|korea", "K-Dramas", "TV · K-Dramas"),
        S("t|action", "Action & Adventure", "TV · Action & Adventure"),
        S("t|horror", "Horror (TV)", "TV · Horror"),
    )

    val ALL: List<S> = DEFAULTS + CATALOG
    private val byKey = ALL.associateBy { it.key }

    fun find(key: String): S? = byKey[key]

    private fun defaultState(): List<State> = ALL.map { State(it.key, it.isDefault) }

    /** Saved order + flags; unknown keys dropped, new catalog entries appended. */
    fun load(): MutableList<State> {
        val raw = sharedPref?.getString(PREF_KEY, null)
            ?: return defaultState().toMutableList()
        val saved = try {
            mapper.readTree(raw).mapNotNull { n ->
                val key = n["k"]?.asText() ?: return@mapNotNull null
                val s = byKey[key] ?: return@mapNotNull null
                val name = n["n"]?.asText()?.trim()?.takeIf { it.isNotEmpty() && !s.isDefault }
                State(key, n["e"]?.asBoolean() ?: false, name)
            }.distinctBy { it.key }.toMutableList()
        } catch (_: Exception) { return defaultState().toMutableList() }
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

    fun reset() { sharedPref?.edit()?.remove(PREF_KEY)?.apply() }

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
