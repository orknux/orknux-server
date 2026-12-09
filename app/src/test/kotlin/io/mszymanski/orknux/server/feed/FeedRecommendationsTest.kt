package io.mszymanski.orknux.server.feed

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Feeds to follow next, read off the directory and the feeds already followed.
 * The rule alone: the directory is handed in, as [FeedCatalog] would hand it.
 */
class FeedRecommendationsTest {

    private fun entry(title: String, url: String) = FeedCatalogEntry(title, url, "$title, described", "en")

    private val directory = FeedCatalogView(
        version = 1,
        updatedAt = "2026-12-01",
        attribution = "test",
        license = "CC0-1.0",
        groups = listOf(
            FeedCatalogGroup(
                "topics", "Topics",
                listOf(
                    FeedCatalogCategory(
                        "tech", "Technology",
                        listOf(
                            entry("Byte Weekly", "https://byte.example/feed"),
                            entry("Kernel News", "https://kernel.example/rss"),
                            entry("Chip Talk", "https://chips.example/feed.xml"),
                        ),
                    ),
                    FeedCatalogCategory(
                        "science", "Science",
                        listOf(entry("Lab Notes", "https://lab.example/feed"), entry("Star Gazer", "https://stars.example/rss")),
                    ),
                    FeedCatalogCategory("sport", "Sport", listOf(entry("Goal", "https://goal.example/rss"))),
                ),
            ),
            FeedCatalogGroup(
                "countries", "Countries",
                listOf(FeedCatalogCategory("poland", "Poland", listOf(entry("Kernel News", "https://kernel.example/rss"), entry("Wiadomości", "https://wiadomosci.example/rss")))),
            ),
        ),
    )

    private fun rss(name: String, url: String, site: String? = null) =
        FeedSource(workspaceId = 1, kind = FeedSourceKind.RSS, name = name, url = url, siteUrl = site, createdBy = "alice")

    @Test
    fun `the other feeds of what is read are suggested, most-led-to first, never one already followed`() {
        val found = FeedRecommendations.recommend(
            listOf(
                rss("Byte", "http://www.byte.example/feed/"),
                rss("Lab", "https://lab.example/feed"),
                // Filed under both Technology and Poland, so it leads to both.
                rss("Kernel", "https://kernel.example/rss"),
            ),
            directory,
        )

        assertThat(found.map { it.title }).containsExactly("Chip Talk", "Star Gazer", "Wiadomości")
        assertThat(found.first().because).containsExactly("Byte", "Kernel")
        assertThat(found.first().category).isEqualTo("Technology")
        assertThat(found.map { it.url }).doesNotContain("https://byte.example/feed", "https://lab.example/feed", "https://kernel.example/rss")
        assertThat(found.map { it.title }).describedAs("a topic nothing read is filed under").doesNotContain("Goal")
    }

    @Test
    fun `a source not in the directory is found by its site`() {
        val found = FeedRecommendations.recommend(listOf(rss("Stars blog", "https://blog.other.example/atom", site = "https://stars.example/")), directory)

        // The site's own feed too, after the rest: it is read already, through another of its addresses.
        assertThat(found.map { it.title }).containsExactly("Lab Notes", "Star Gazer")
        assertThat(found.first().because).containsExactly("Stars blog")
    }

    @Test
    fun `nothing filed, nothing suggested, and the limit holds`() {
        assertThat(FeedRecommendations.recommend(listOf(rss("Elsewhere", "https://nowhere.example/rss")), directory)).isEmpty()
        assertThat(FeedRecommendations.recommend(listOf(rss("Byte", "https://byte.example/feed")), directory, limit = 1)).hasSize(1)
    }
}
