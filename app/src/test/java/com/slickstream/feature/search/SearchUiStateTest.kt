package com.slickstream.feature.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchUiStateTest {

    @Test fun typingIsNotNoResults() {
        val typed = SearchUiState(query = "b")
        assertFalse(typed.isEmpty)
        assertTrue(typed.isIdle)
    }

    @Test fun noResultsOnlyForTheTextThatWasSearched() {
        val settled = SearchUiState(query = "zzz ", searchedQuery = "zzz")
        assertTrue(settled.isEmpty)
        assertFalse(settled.isIdle)
        assertFalse(settled.copy(query = "zzzz").isEmpty)
        assertFalse(settled.copy(isLoading = true).isEmpty)
        assertFalse(settled.copy(errorMessage = "offline").isEmpty)
    }
}
