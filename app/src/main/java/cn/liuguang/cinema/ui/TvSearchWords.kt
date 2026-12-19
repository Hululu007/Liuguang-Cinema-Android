package cn.liuguang.cinema.ui

import androidx.compose.runtime.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val castSeparator = Regex("[、,，/;；|\\s]+")

private val unknownNames = setOf("未知","暂无","不详","佚名","未知演员","未知导演","null")
internal fun Film.tvCredits(): Sequence<String> = sequenceOf(director,actor)
    .map { it.take(256) }
    .filterNot { "://" in it || '<' in it || '=' in it }
    .flatMap { it.splitToSequence(castSeparator) }
    .filter { it.length in 2..32 && it !in unknownNames }
    .distinct().take(12)

internal data class TvMatches(val choices: List<TvPrediction> = emptyList(), val ready: Boolean = true,
    val previews: List<SearchGroup> = emptyList())

/** Only real cards from the current scope can open from the keyboard. History,
 * remote phrases and trending words alone cannot create a playable result. */
internal class TvTitleIndex(private val words: TitlePronunciations, cards: List<Film>) {
    // Index the same authorized cards used by title previews. An actor in history
    // or a remote suggestion must never grant access to a different source.
    private val previews = buildMap<String,MutableList<Film>> {
        for (film in cards) getOrPut(film.name.trim().lowercase()) { mutableListOf() }.add(film)
        for (film in cards) for (person in film.tvCredits()) {
            getOrPut(person.lowercase()) { mutableListOf() }.add(film)
        }
    }

    suspend fun lookup(term: String): TvMatches {
        val hits = words.predict(term)
        if (term.length == 1 && term[0].code < 128) return TvMatches(hits)
        val films = hits.asSequence().flatMap { previews[it.title.lowercase()].orEmpty() }
            .distinctBy { it.identity }.take(48).toList()
        return TvMatches(hits,previews=groupSearch(films).take(6))
    }
}

/** Apply the same scope before allocating either the prediction budget or
 * a direct-open card. A library entry alone contributes words, never a URL. */
internal fun buildTvIndex(rows: Sequence<Film>, library: Sequence<Film>, recent: List<String>,
                          popular: List<String>, inScope: (String)->Boolean,
                          allowed: (String)->Boolean): TvTitleIndex {
    val origins = mutableMapOf<String,Boolean>()
    val cards = rows.filter { film ->
        film.vodTag.isBlank() && origins.getOrPut(film.site) { inScope(film.site) && allowed(film.site) }
    }.distinctBy { it.identity }.take(1600).toList()
    // Keep part of the 2400-word limit for the library, even after browsing
    // a very large directory. A hundred sources of one film cost one word.
    val indexed = cards.mapTo(mutableSetOf()) { it.name.trim().lowercase() }
    val remembered = library.filter { it.vodTag.isBlank() && inScope(it.site) &&
        it.name.isNotBlank() && indexed.add(it.name.trim().lowercase()) }.take(320).toList()
    val films = cards.asSequence() + remembered.asSequence()
    val cast = films.flatMap { it.tvCredits() }
    val names = recent.asSequence() + films.map { it.name } + popular.asSequence() + cast
    return TvTitleIndex(TitlePronunciations(names),cards)
}

/** Suggestions are words, never fabricated playback results. Query the real site when
 * the viewer confirms a word unless they opted in to site hints. A private session
 * may use just its on-screen catalog. */
@Composable internal fun tvWords(model: CinemaModel, term: String, recent: List<String>,
                                 private: Boolean, revision: Long, generation: Long,
                                 suggest: Boolean): TvMatches {
    val scope = model.searchScope
    val subset = model.searchSubset
    val page = model.page
    val results = model.search.results
    val library = if (private) emptyList() else key(revision) {
        val items by produceState<List<Film>>(emptyList(),model.store) {
            value = withContext(Dispatchers.Default) {
                model.store.bookmarked("history") + model.store.bookmarked("favorites")
            }
        }
        items
    }
    val popular = if (!private && model.store.flag(FilmDiscovery.POPULAR)) {
        val list by produceState<List<String>>(emptyList(),model.discovery) {
            value = model.discovery.popular {
                !model.store.flag("private") && model.store.flag(FilmDiscovery.POPULAR)
            }.map { it.title }
        }
        list
    } else emptyList()
    val account by model.store.biliRevision.collectAsState()
    val drives by model.store.driveRevision.collectAsState()
    val index = key(generation,scope,subset,private,account,drives) {
        val titles by produceState<TvTitleIndex?>(null, page,results,library,recent,popular) {
            value = withContext(Dispatchers.Default) {
                val pages = if (private) emptyList() else model.catalog.predictionPages {
                    matchesScope(it,scope,subset)
                }
                val rows = (sequenceOf(page.current.films,page.home.films,results)+pages.asSequence()).flatten()
                buildTvIndex(rows,library.asSequence(),recent,popular,{ matchesScope(it,scope,subset) }) { id ->
                    model.catalog.find(id)?.let { source -> model.catalog.authorized(source) &&
                        (source.offersSearch || source.recommendationShelf) } == true
                }
            }
        }
        titles
    }
    if (term.isEmpty()) return TvMatches()
    return key(term,scope,subset,private,generation,account,drives,suggest) {
        val local by key(index) {
            produceState<TvMatches?>(null) {
                val ready = index ?: return@produceState
                value = withContext(Dispatchers.Default) { ready.lookup(term) }
            }
        }
        val fetched by produceState<List<String>>(emptyList()) {
            if (suggest && !private) {
                delay(330)
                model.streamPredictions(term,scope,library) { value = it }
            }
        }
        val remote by produceState<List<TvPrediction>>(emptyList(),fetched) {
            val names = fetched
            if (names.isNotEmpty()) value = withContext(Dispatchers.Default) {
                val additional = TitlePronunciations(names.asSequence()).predict(term)
                // A service may supply a translation with a different spelling.
                additional + names.map { TvPrediction(it,90,false) }
            }
        }
        remember(local,remote) {
            TvMatches((local?.choices.orEmpty()+remote).sortedBy { it.rank }.distinctBy { it.title.lowercase() }.take(9),
                ready=local!=null,previews=local?.previews.orEmpty())
        }
    }
}
