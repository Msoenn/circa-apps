package org.circa.exercise.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.wear.compose.material3.AppScaffold
import org.circa.exercise.data.Live
import org.circa.exercise.model.ActivityType

/** The app's screens. */
sealed interface Screen {
    data object List : Screen
    data object More : Screen
    data class Countdown(val type: ActivityType) : Screen
    data object Live : Screen
    data object Controls : Screen
    data object ConfirmEnd : Screen
    data object ConfirmDiscard : Screen
    data object Summary : Screen
}

/** What the screens can ask the activity to do. */
interface Actions {
    fun pick(type: ActivityType)
    fun go(s: Screen)
    fun back()
    fun toggle()
    fun save()
    fun discard()
    fun done()
    fun keepAuto()
    fun discardAuto()
    fun useGps()
}

@Composable
fun ExerciseApp(screen: Screen, last: ActivityType?, a: Actions) {
    val view by Live.view.collectAsState()
    val pending by Live.pending.collectAsState()
    val workout = screen == Screen.Live || screen == Screen.Controls
    AppScaffold(timeText = {}, modifier = Modifier.fillMaxSize()) {
        // A recording's two pages are a real pager (WorkoutScreen); the other screens take swipe right as BACK.
        Box(Modifier.fillMaxSize().then(if (workout) Modifier else Modifier.swipes(onRight = { a.back() }))) {
            when (screen) {
                Screen.List -> ActivityListScreen(last, a::pick) { a.go(Screen.More) }
                Screen.More -> MoreScreen(a::pick)
                is Screen.Countdown -> CountdownScreen(screen.type, onGo = { a.pick(screen.type) }, onCancel = { a.go(Screen.List) })
                Screen.Live, Screen.Controls -> view?.let { WorkoutScreen(it, controls = screen == Screen.Controls, a) }
                Screen.ConfirmEnd -> ConfirmEndScreen(onSave = a::save, onDiscard = { a.go(Screen.ConfirmDiscard) })
                Screen.ConfirmDiscard -> ConfirmDiscardScreen(onKeep = { a.go(Screen.ConfirmEnd) }, onDiscard = a::discard)
                Screen.Summary -> pending?.let { SummaryScreen(it, a::done) }
            }
        }
    }
}
