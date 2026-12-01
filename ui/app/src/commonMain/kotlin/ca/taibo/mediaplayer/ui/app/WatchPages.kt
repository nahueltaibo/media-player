package ca.taibo.mediaplayer.ui.app

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/** A movie's or a show's page. */
@Composable
fun WatchPage(route: Route, services: AppServices, navigator: Navigator, padding: PaddingValues) {
    val title = remember(route) {
        when (route) {
            is Route.Movie -> services.library.item(route.id)?.title
            is Route.Show -> services.library.item(route.id)?.title
            else -> null
        }.orEmpty()
    }
    LazyColumn(contentPadding = padding) { item { PageBar(title, navigator) } }
}
