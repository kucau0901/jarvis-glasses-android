package app.jarvis.glasses.chat

import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The screen of the browser Jarvis works in, as `GET /api/browser/screen` gives it (docs/api.md,
 * "The browser's screen", in jarvis-voice-agent): a base64 JPEG, and its size in the browser's own
 * points, which is what a press is sent in.
 */
@Serializable
data class BrowserScreen(val jpeg: String = "", val width: Int = 0, val height: Int = 0, val url: String = "", val title: String = "") {
  /** What the card says above the picture: the page's title, or its address when it has none. */
  val heading: String
    get() = title.trim().ifEmpty { url.trim() }

  /**
   * Where on the browser's own screen a point on the picture is: ([x], [y]) on a picture drawn
   * [shownWidth] by [shownHeight]. Null before there is a picture to press on. A finger dragged off
   * the picture's edge stays on the edge.
   */
  fun at(x: Float, y: Float, shownWidth: Int, shownHeight: Int): Point? {
    if (width <= 0 || height <= 0 || shownWidth <= 0 || shownHeight <= 0) return null
    return Point((x / shownWidth * width).roundToInt().coerceIn(0, width), (y / shownHeight * height).roundToInt().coerceIn(0, height))
  }

  /** The middle of the screen, where the scroll buttons turn the wheel. */
  val middle: Point
    get() = Point(width / 2, height / 2)

  data class Point(val x: Int, val y: Int)
}

/** What a person does to the browser, as `POST /api/browser/input` takes each one. */
object BrowserInput {
  /** Jarvis takes at most this many events at once. */
  const val MOST = 80

  /** The keys Jarvis passes on as keys; anything else is typed as [text]. */
  const val ENTER = "Enter"
  const val BACKSPACE = "Backspace"

  /** One turn of the scroll buttons, as the web's Up and Down (ui/Browser.ts there). */
  const val WHEEL = 500

  /** [type]: "down", "move" or "up". A tap is down then up. */
  fun mouse(type: String, at: BrowserScreen.Point): JsonObject = buildJsonObject {
    put("kind", "mouse")
    put("type", type)
    put("x", at.x)
    put("y", at.y)
  }

  /** Scrolling at [at]: [dy] down the page, negative for up. */
  fun wheel(at: BrowserScreen.Point, dy: Int): JsonObject = buildJsonObject {
    put("kind", "wheel")
    put("x", at.x)
    put("y", at.y)
    put("dy", dy)
  }

  /** Typed into whatever has the keyboard on the page. */
  fun text(text: String): JsonObject = buildJsonObject {
    put("kind", "text")
    put("text", text)
  }

  fun key(key: String): JsonObject = buildJsonObject {
    put("kind", "key")
    put("key", key)
  }

  val back: JsonObject = buildJsonObject { put("kind", "back") }

  /** The request's body: `{"events": [...]}`. */
  fun body(events: List<JsonObject>): JsonObject = buildJsonObject { put("events", buildJsonArray { for (e in events) add(e) }) }
}

/**
 * A hand on the browser's picture. Short taps fit in one POST, and a drag's latest move
 * is sent without waiting for the picture. Everything is sent one request after
 * another, in the order it was done, so nothing overtakes: a release never lands before its press.
 *
 * [post] is `POST /api/browser/input`; an unconfirmed delivery is reported without echoing input.
 */
class BrowserHand(
    private val scope: CoroutineScope,
    private val post: suspend (List<JsonObject>) -> Unit,
    private val sending: Mutex = Mutex(),
    private val said: (String) -> Unit = {},
) {
  private val down = JsonPrimitive("down")
  private val up = JsonPrimitive("up")
  private var press: JsonObject? = null
  private var move: JsonObject? = null
  private var last: BrowserScreen.Point? = null
  private var gesture: Job? = null
  private var moving = false
  private var inputVersion = 0
  private var closed = false
  private var remoteHeld = false
  private val changes = Channel<Unit>(Channel.CONFLATED)

  /** Wake the picture immediately after an input request, without blocking in-flight capture. */
  suspend fun awaitChange(maxMillis: Long): Boolean = withTimeoutOrNull(maxMillis) { changes.receive(); true } ?: false

  /** A finger is down on the picture. */
  var held = false
    private set

  fun down(at: BrowserScreen.Point) {
    if (closed || held) return
    held = true
    last = at
    press = BrowserInput.mouse("down", at)
    schedule()
  }

  fun move(at: BrowserScreen.Point) {
    if (!held || at == last) return
    last = at
    move = BrowserInput.mouse("move", at)
    schedule()
  }

  fun up(at: BrowserScreen.Point?) {
    if (!held) return
    held = false
    gesture?.cancel()
    send(taken() + BrowserInput.mouse("up", at ?: last ?: BrowserScreen.Point(0, 0)))
  }

  /** The touch was taken away (a second finger, the list scrolling): let go in a corner, so nothing on the page is pressed. */
  fun cancel() {
    if (!held) return
    held = false
    gesture?.cancel()
    move = null
    // If down was still waiting to be sent, nothing was pressed remotely.
    if (press != null) { press = null; return }
    val corner = BrowserScreen.Point(0, 0)
    send(listOf(BrowserInput.mouse("move", corner), BrowserInput.mouse("up", corner)))
  }

  private fun schedule() {
    if (gesture?.isActive == true || moving) return
    gesture = scope.launch {
      delay(32)
      gesture = null
      if (!held) return@launch
      moving = true
      enqueue(taken()) {
        moving = false
        if (held && (press != null || move != null)) schedule()
      }
    }
  }

  /** [events] after everything sent before them; more than Jarvis takes at once go as several requests. */
  fun send(events: List<JsonObject>) = enqueue(events)

  /** Drop unsent input on explicit close, but let an in-flight request finish before releasing. */
  fun close() {
    if (closed) return
    closed = true
    inputVersion++
    held = false
    gesture?.cancel()
    taken()
    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { sending.withLock { releaseRemote() } }
  }

  private suspend fun releaseRemote() {
    if (!remoteHeld) return
    remoteHeld = false
    val corner = BrowserScreen.Point(0, 0)
    try {
      post(listOf(BrowserInput.mouse("move", corner), BrowserInput.mouse("up", corner)))
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      // Cleanup is best-effort; do not retry against a potentially changed page.
    }
  }

  private fun enqueue(events: List<JsonObject>, finished: () -> Unit = {}) {
    if (closed || events.isEmpty()) return
    val version = inputVersion
    // Undispatched callers queue on the mutex in the order they came: it is fair.
    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
      try {
        sending.withLock {
          for (some in events.chunked(BrowserInput.MOST)) {
            if (version != inputVersion || closed) break
            try {
              if (some.any { it["type"] == down }) remoteHeld = true
              post(some)
              for (event in some) when (event["type"]) {
                down -> remoteHeld = true
                up -> remoteHeld = false
                else -> Unit
              }
              if (!closed) { said(""); changes.trySend(Unit) }
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              // Never submit after typing whose delivery is uncertain.
              inputVersion++
              held = false
              gesture?.cancel()
              taken()
              if (!closed) {
                said("The browser didn't confirm that input. Check the page before trying again.")
                changes.trySend(Unit)
                releaseRemote()
              }
              break
            }
          }
        }
      } finally {
        finished()
      }
    }
  }

  private fun taken(): List<JsonObject> = listOfNotNull(press, move).also { press = null; move = null }
}
