package `in`.synthora.musicbox.viewmodels

import org.junit.Assert.*
import org.junit.Test

class SearchCancellationTest {
    @Test fun editingOrClearingAnInflightSearchEnablesSubmission() {
        val busy = SearchUiState(query = "cat", isSearching = true, suggestions = listOf("cats"), error = "old")
        for (query in listOf("cater", "", " ")) {
            val state = busy.editQuery(query)
            assertEquals(query, state.query)
            assertFalse(state.isSearching)
            assertTrue(state.suggestions.isEmpty())
            assertNull(state.error)
            assertEquals(query.isNotBlank(), state.isShowingSuggestions)
        }
    }
}
