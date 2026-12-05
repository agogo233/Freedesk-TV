package com.freedesk.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class RepositorySelectionTest {
    @Test fun contentSourcesIncludesEveryEnabledRepositoryAndExcludesDisabledRepositories() {
        val first = Source("repo-a-source", "仓A来源", "https://a.example/api", 1, origin = "https://a.example/repo.json")
        val second = Source("repo-b-source", "仓B来源", "https://b.example/api", 1, origin = "https://b.example/repo.json")
        val disabled = Source("repo-c-source", "仓C来源", "https://c.example/api", 1, origin = "https://c.example/repo.json")

        val state = AppState(
            sources = listOf(first, second, disabled),
            activeRepository = first.origin,
            enabledRepositories = setOf(first.origin, second.origin),
        )

        assertEquals(setOf(first.id, second.id), state.contentSources.map { it.id }.toSet())
    }

    @Test fun legacyStateWithoutEnabledSetStillUsesCurrentRepository() {
        val first = Source("legacy-a", "旧仓", "https://a.example/api", 1, origin = "https://a.example/repo.json")
        val second = Source("legacy-b", "其他仓", "https://b.example/api", 1, origin = "https://b.example/repo.json")

        val state = AppState(sources = listOf(first, second), activeRepository = first.origin)

        assertEquals(listOf(first), state.contentSources)
    }
}
