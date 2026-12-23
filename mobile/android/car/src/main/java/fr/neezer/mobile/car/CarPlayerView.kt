package fr.neezer.mobile.car

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The car overlay's player, in three sizes, each one gesture-first:
 *
 *  - ULTRA, the small dot: one 76 dp round button (accent 2 dp ring, sleeve,
 *    half scrim, play/pause). Tap plays/pauses, left/right skip, up opens the
 *    card, a long press shrinks to the bar, a long press then a move drags it.
 *    Unchanged on purpose (the owner: « il est nickel »).
 *  - MINI, the bar: 248 × 56 dp, a 40 dp sleeve carrying the play/pause glyph
 *    and ONE title line, with a 28 × 3 dp grab handle on top (Material's bottom
 *    sheet handle, the platform's own « this lifts » sign). No button: tap
 *    plays/pauses, left/right skip, up opens the card, down shrinks to the dot,
 *    a long press shrinks to the dot, a long press then a move drags it. The
 *    title leans with a horizontal finger so the skip is felt before it fires.
 *  - FULL, the card: sleeve, title, artist and « Réduire »; heart, the 92 dp
 *    play button and the shuffle toggle; Playlists / Recherche. Previous/next
 *    are gestures on the whole card (left/right, the header leans with the
 *    finger), down reduces to the bar, a long press then a move drags it.
 *
 * Gestures share [CarGesture]'s thresholds (long press 550 ms, swipe 40 dp, tap
 * under 14 dp). A cancelled touch, a second finger, the view being hidden and a
 * size change all drop the pending long press; a tap goes through performClick
 * so TalkBack and the click sound keep working, and every gesture is ALSO an
 * accessibility action (« Titre précédent », « Titre suivant »…), so removing a
 * button never removes the command for a TalkBack user. Left is the next
 * title, as everywhere in the app, unless [CarPrefs.invertSwipe].
 *
 * Everything the view knows comes from [render]; every action leaves through
 * [CarHost]. It owns no playback state, no audio and no network.
 *
 * Placement: add it with MATCH_PARENT width and WRAP_CONTENT height for
 * FULL/MINI (the service sizes the window to the card or the bar). In ULTRA it
 * measures itself 76 x 76 dp. Call the public methods on the main thread.
 */
@SuppressLint("ClickableViewAccessibility")
class CarPlayerView(context: Context, private val host: CarHost) : FrameLayout(context) {

    private companion object {
        const val ULTRA_DP = 76
        const val BAR_COVER_DP = 40
        /** The visual floor for the FULL controls when the row is tight. */
        const val MIN_TARGET_DP = 56
        /** The Material touch-target floor (C48): every clickable box is this big. */
        const val TOUCH = 48
        const val PRESS_ALPHA = 0.86f
        /** A size change fades the new face in (the design system's short motion). */
        const val SIZE_FADE_MS = 160L
        /** The leaning header/title springs back over this. */
        const val SETTLE_MS = 180L
        const val SHUFFLE_FADE_MS = 160L

        // SwipeCard's states.
        const val IDLE = 0
        const val PENDING = 1
        const val ARMED = 2
        const val SWIPING = 3
        const val DRAGGING = 4
        const val DEFAULT_ULTRA_DESCRIPTION =
            "Sillon : toucher pour lire, glisser à gauche pour le titre suivant, " +
                "à droite pour le titre précédent, vers le haut pour développer, " +
                "appui long pour réduire en barre."
    }

    private var size: CarSize = CarSize.FULL
    private var driving = false
    private var ready = false

    // The last values drawn, so a 1 s tick does not restyle the overlay.
    private var shownTitle: String? = "Aucun titre"
    private var shownArtist: String? = ""
    private var shownSeed: String? = ""
    private var shownCover: String? = ""
    private var shownPlaying = false
    private var shownFavorite = false
    private var shownShuffle = false
    /** Whole seconds drawn on the FULL card's clocks (-1: not drawn yet). */
    private var shownElapsed = -1L
    private var shownTotal = -1L
    private var lastNow: CarNow? = null
    private var shownUltraDescription = DEFAULT_ULTRA_DESCRIPTION

    private val gestures = mutableListOf<Gesture>()

    // ----------------------------------------------------------------- BAR

    private val barCover = CarCoverView(context).apply {
        sizeDp = BAR_COVER_DP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val barPlayIcon = icon("play", 18, CarStyle.TX)

    /** The sleeve, its scrim and the play/pause glyph: the tap's visible meaning. */
    private val barSleeve = FrameLayout(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(12f).toFloat())
            }
        }
        clipToOutline = true
        addView(barCover, FrameLayout.LayoutParams(dp(BAR_COVER_DP.toFloat()), dp(BAR_COVER_DP.toFloat())))
        addView(
            View(context).apply {
                setBackgroundColor(veil(CarStyle.BG, 0.45f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        addView(
            barPlayIcon,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
    }

    private val barTitle = label("Aucun titre", 16f, CarStyle.TX, bold = true).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** What leans with a horizontal finger: the sleeve and the title. */
    private val barRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8f), 0, dp(14f), 0)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(barSleeve, LinearLayout.LayoutParams(dp(BAR_COVER_DP.toFloat()), dp(BAR_COVER_DP.toFloat())))
        addView(
            barTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10f)
            },
        )
    }

    /** Material 3's bottom-sheet drag handle, scaled to the bar: « this lifts ». */
    private val barHandle = View(context).apply {
        background = CarStyle.roundRect(context, veil(CarStyle.TX, 0.32f), Color.TRANSPARENT, 2f, 0f)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val barPanel = FrameLayout(context).apply {
        isClickable = true
        isFocusable = true
        minimumHeight = dp(CarPlacement.BAR_HEIGHT_DP)
        addView(
            barRow,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CarPlacement.BAR_HEIGHT_DP)),
        )
        addView(
            barHandle,
            FrameLayout.LayoutParams(dp(28f), dp(3f), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(4f)
            },
        )
    }

    // ---------------------------------------------------------------- FULL

    private val fullCover = CarCoverView(context).apply {
        sizeDp = 72
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val fullTitle = label("Aucun titre", 26f, CarStyle.TX, display = true, bold = true).apply {
        letterSpacing = -0.02f
    }

    private val fullArtist = label("", 17f, CarStyle.DIM)

    private val fullReduce = iconButton(
        sizeDp = 48,
        fill = veil(CarStyle.TX, 0.10f),
        stroke = Color.TRANSPARENT,
        strokeDp = 0f,
        icon = icon("chevronDown", 22, CarStyle.TX),
        description = "Réduire en barre",
        onClick = { requestSize(CarSize.MINI) },
    )

    /** The sleeve and the two lines: what leans with a horizontal swipe. */
    private val fullText = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        textColumn.addView(fullTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        textColumn.addView(
            fullArtist,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2f) },
        )
        addView(fullCover, LinearLayout.LayoutParams(dp(72f), dp(72f)))
        addView(
            textColumn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14f)
                marginEnd = dp(14f)
            },
        )
    }

    private val fullHeader = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(fullText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(fullReduce, LinearLayout.LayoutParams(dp(48f), dp(48f)))
    }

    /** Where the title stands: the clock played, the line, the clock of its length. */
    private val fullElapsed = label("0:00", 13f, CarStyle.DIM).apply {
        // Digits of one width, so the clock does not shiver as it counts.
        fontFeatureSettings = "tnum"
    }

    private val fullLength = label("0:00", 13f, CarStyle.DIM).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.END
    }

    private val fullLine = CarProgressView(context).apply {
        trackColor = veil(CarStyle.TX, 0.18f)
        fillColor = CarStyle.AC
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val fullProgress = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(fullElapsed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            fullLine,
            LinearLayout.LayoutParams(0, dp(4f), 1f).apply {
                marginStart = dp(10f)
                marginEnd = dp(10f)
            },
        )
        addView(fullLength, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private val heartIcon = icon("heart", 30, CarStyle.TX)

    private val fullHeart = iconButton(
        sizeDp = 64,
        fill = Color.TRANSPARENT,
        stroke = Color.TRANSPARENT,
        strokeDp = 0f,
        icon = heartIcon,
        description = "Ajouter aux favoris",
        onClick = { host.toggleFavorite(); confirm() },
    )

    private val fullPlayIcon = icon("play", 36, CarStyle.ONAC)

    private val fullPlay = iconButton(
        sizeDp = 92,
        fill = CarStyle.AC,
        stroke = Color.TRANSPARENT,
        strokeDp = 0f,
        icon = fullPlayIcon,
        description = "Lire",
        onClick = { host.togglePlay(); confirm() },
    )

    private val shuffleIcon = icon("shuffle", 28, CarStyle.TX)

    /** The heart's twin on the other side of play: off = a line glyph, on = accent on an accent veil. */
    private val fullShuffle = iconButton(
        sizeDp = 64,
        fill = Color.TRANSPARENT,
        stroke = Color.TRANSPARENT,
        strokeDp = 0f,
        icon = shuffleIcon,
        description = "Aléatoire",
        onClick = { host.toggleShuffle(); confirm() },
    )

    private val fullControls = SpaceBetweenRow(context, MIN_TARGET_DP).apply {
        setPadding(dp(6f), 0, dp(6f), 0)
        addView(fullHeart, ViewGroup.LayoutParams(dp(64f), dp(64f)))
        addView(fullPlay, ViewGroup.LayoutParams(dp(92f), dp(92f)))
        addView(fullShuffle, ViewGroup.LayoutParams(dp(64f), dp(64f)))
    }

    private val playlistsButton = wideButton(
        fill = veil(CarStyle.TX, 0.08f),
        stroke = veil(CarStyle.TX, 0.35f),
        contentColor = CarStyle.TX,
        iconName = "playlist",
        title = "Playlists",
        onClick = { host.setScreen(CarScreen.PLAYLISTS) },
    )

    private val searchButton = wideButton(
        fill = CarStyle.AC,
        stroke = Color.TRANSPARENT,
        contentColor = CarStyle.ONAC,
        iconName = "search",
        title = "Recherche",
        onClick = { host.setScreen(CarScreen.SEARCH) },
    )

    private val fullScreens = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(playlistsButton, LinearLayout.LayoutParams(0, dp(64f), 1f))
        addView(
            searchButton,
            LinearLayout.LayoutParams(0, dp(64f), 1f).apply { marginStart = dp(10f) },
        )
    }

    private val fullPanel = SwipeCard(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14f), dp(14f), dp(14f), dp(16f))
        addView(fullHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            fullProgress,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
                marginStart = dp(4f)
                marginEnd = dp(4f)
            },
        )
        addView(
            fullControls,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) },
        )
        addView(
            fullScreens,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) },
        )
    }

    // --------------------------------------------------------------- ULTRA

    private val ultraCover = CarCoverView(context).apply {
        sizeDp = ULTRA_DP
        round = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val ultraScrim = View(context).apply {
        setBackgroundColor(veil(CarStyle.BG, 0.50f))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val ultraIcon = icon("play", 30, CarStyle.TX)

    private val ultraBorder = View(context).apply {
        // A 2 dp ring, inset by 1 dp so the stroke is not clipped by the
        // circular outline: the prototype's 2 px #D2FF3C border.
        background = InsetDrawable(
            CarStyle.roundRect(context, Color.TRANSPARENT, CarStyle.AC, 999f, 2f),
            dp(1f),
        )
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val ultraPanel = FrameLayout(context).apply {
        isClickable = true
        isFocusable = true
        contentDescription = DEFAULT_ULTRA_DESCRIPTION
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        clipToOutline = true
        elevation = dp(4f).toFloat()

        addView(ultraCover, FrameLayout.LayoutParams(dp(ULTRA_DP.toFloat()), dp(ULTRA_DP.toFloat())))
        addView(ultraScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(
            ultraIcon,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        addView(ultraBorder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    init {
        addView(barPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(fullPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            ultraPanel,
            FrameLayout.LayoutParams(
                dp(ULTRA_DP.toFloat()),
                dp(ULTRA_DP.toFloat()),
                Gravity.END or Gravity.BOTTOM,
            ),
        )

        barPanel.visibility = GONE
        fullPanel.visibility = VISIBLE
        ultraPanel.visibility = GONE

        attachGesture(
            barPanel,
            tap = { host.togglePlay(); confirm() },
            long = { requestSize(CarSize.ULTRA) },
            left = { swipe(CarSwipe.LEFT) },
            right = { swipe(CarSwipe.RIGHT) },
            up = { openFull() },
            down = { requestSize(CarSize.ULTRA) },
            longDrag = true,
            follow = barRow,
        )
        attachGesture(
            ultraPanel,
            tap = { host.togglePlay(); confirm() },
            long = { requestSize(CarSize.MINI) },
            left = { swipe(CarSwipe.LEFT) },
            right = { swipe(CarSwipe.RIGHT) },
            up = { openFull() },
            longDrag = true,
        )

        // Every gesture is also a named action: TalkBack lists them, so the
        // commands that left the screen as buttons stay reachable.
        for (panel in listOf<View>(barPanel, ultraPanel, fullPanel)) {
            ViewCompat.addAccessibilityAction(panel, "Titre précédent") { _, _ ->
                skip(forward = false); true
            }
            ViewCompat.addAccessibilityAction(panel, "Titre suivant") { _, _ ->
                skip(forward = true); true
            }
        }
        ViewCompat.addAccessibilityAction(barPanel, "Développer") { _, _ -> openFull(); true }
        ViewCompat.addAccessibilityAction(barPanel, "Réduire en point") { _, _ ->
            requestSize(CarSize.ULTRA); true
        }
        updateBarDescription()

        ready = true
    }

    // ------------------------------------------------------------ contract

    /**
     * Draws [now], or the empty state when the service has nothing yet. Only
     * the fields the car shows are touched: the position is drawn on the FULL
     * card alone, and only when its whole second moves, so a tick of the bar or
     * the dot costs a comparison.
     */
    fun render(now: CarNow?) {
        val n = now ?: CarNow()
        lastNow = n

        val title = n.title.ifBlank { "Aucun titre" }
        if (title != shownTitle) {
            shownTitle = title
            barTitle.text = title
            fullTitle.text = title
        }
        if (n.artist != shownArtist) {
            shownArtist = n.artist
            fullArtist.text = n.artist
        }

        // The sleeve's seed is the track's identity (album/title/artist), not
        // the cover URL, so the three sizes keep the same grooves even if the
        // URL carries a size. The URL itself paints the real cover; both are
        // set here, and the image arrives off the main thread.
        val seed = listOf(n.album, n.title, n.artist)
            .filter { it.isNotBlank() }
            .joinToString("\u0000")
        if (seed != shownSeed) {
            shownSeed = seed
            barCover.seed = seed
            fullCover.seed = seed
            ultraCover.seed = seed
        }
        val cover = n.cover.trim()
        if (cover != shownCover) {
            shownCover = cover
            barCover.coverUrl = cover
            fullCover.coverUrl = cover
            ultraCover.coverUrl = cover
        }

        if (n.playing != shownPlaying) {
            shownPlaying = n.playing
            val glyph = if (n.playing) "pause" else "play"
            barPlayIcon.name = glyph
            fullPlayIcon.name = glyph
            ultraIcon.name = glyph
            fullPlay.contentDescription = if (n.playing) "Mettre en pause" else "Lire"
        }

        val favorite = n.favorite == true
        if (favorite != shownFavorite) {
            shownFavorite = favorite
            heartIcon.filled = favorite
            heartIcon.color = if (favorite) CarStyle.AC else CarStyle.TX
            fullHeart.isSelected = favorite
            fullHeart.contentDescription =
                if (favorite) "Retirer des favoris" else "Ajouter aux favoris"
        }

        if (n.shuffle != shownShuffle) {
            shownShuffle = n.shuffle
            paintShuffle(n.shuffle, animate = isAttachedToWindow)
        }

        paintProgress(n)
        updateUltraDescription()
        updateBarDescription()
    }

    /** The clocks and the line of the FULL card; nothing is drawn while another size shows. */
    private fun paintProgress(n: CarNow) {
        if (size != CarSize.FULL) return
        val elapsed = if (n.position.isFinite()) n.position.toLong().coerceAtLeast(0L) else 0L
        val total = if (n.duration.isFinite()) n.duration.toLong().coerceAtLeast(0L) else 0L
        if (elapsed == shownElapsed && total == shownTotal) return
        if (elapsed != shownElapsed) fullElapsed.text = CarProgress.clock(n.position)
        if (total != shownTotal) fullLength.text = CarProgress.clock(n.duration)
        shownElapsed = elapsed
        shownTotal = total
        fullLine.setFraction(CarProgress.fraction(n.position, n.duration))
    }

    /** Shows one of the three sizes, the new face fading in. ULTRA is 76 dp square. */
    fun setSize(value: CarSize) {
        if (size == value) return
        size = value
        cancelGestures()
        barPanel.visibility = if (value == CarSize.MINI) VISIBLE else GONE
        fullPanel.visibility = if (value == CarSize.FULL) VISIBLE else GONE
        ultraPanel.visibility = if (value == CarSize.ULTRA) VISIBLE else GONE
        val shown = when (value) {
            CarSize.MINI -> barPanel
            CarSize.FULL -> fullPanel
            CarSize.ULTRA -> ultraPanel
        }
        if (ready && isAttachedToWindow) {
            shown.animate().cancel()
            shown.alpha = 0f
            shown.animate().alpha(1f).setDuration(SIZE_FADE_MS)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            shown.alpha = 1f
        }
        // The clocks were not kept up while another size showed.
        if (value == CarSize.FULL) {
            shownElapsed = -1L
            shownTotal = -1L
            lastNow?.let { paintProgress(it) }
        }
        requestLayout()
        invalidate()
    }

    fun currentSize(): CarSize = size

    /**
     * The car is moving. Gestures in flight are dropped (a speed change in the
     * middle of a long press is not a command), and transport actions get a
     * light haptic tick so the driver learns the tap registered without
     * looking.
     */
    fun setDriving(value: Boolean) {
        if (driving == value) return
        driving = value
        cancelGestures()
    }

    // --------------------------------------------------------- measure/layout

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (size == CarSize.ULTRA) {
            // Ignore a MATCH_PARENT spec: the round button is 76 dp, not the
            // width of the overlay.
            val side = dp(ULTRA_DP.toFloat())
            ultraPanel.measure(
                MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY),
            )
            setMeasuredDimension(side, side)
            return
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // -------------------------------------------------------------- gestures

    private fun openFull() {
        host.setScreen(CarScreen.PLAYER)
        requestSize(CarSize.FULL)
    }

    private fun requestSize(value: CarSize) {
        // Apply locally first so the overlay answers within the frame, then
        // tell the service; a service that echoes setSize() back is a no-op.
        setSize(value)
        host.setSize(value)
    }

    private fun swipe(direction: CarSwipe) {
        val forward = CarGesture.skipsForward(direction, host.prefs.invertSwipe) ?: return
        skip(forward)
    }

    private fun skip(forward: Boolean) {
        confirm()
        if (forward) host.next() else host.previous()
    }

    private fun confirm() {
        if (driving) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** Shuffle's two faces, cross-faded: line glyph, or accent glyph on an accent veil. */
    private fun paintShuffle(on: Boolean, animate: Boolean) {
        fullShuffle.isSelected = on
        fullShuffle.contentDescription = if (on) "Aléatoire activé" else "Aléatoire"
        val toFill = if (on) veil(CarStyle.AC, 0.18f) else Color.TRANSPARENT
        val toGlyph = if (on) CarStyle.AC else CarStyle.TX
        val fromFill = if (on) Color.TRANSPARENT else veil(CarStyle.AC, 0.18f)
        val fromGlyph = if (on) CarStyle.TX else CarStyle.AC
        val circle = CarStyle.roundRect(context, toFill, Color.TRANSPARENT, 32f, 0f)
        fullShuffle.background = circle
        if (!animate) {
            shuffleIcon.color = toGlyph
            return
        }
        val evaluator = ArgbEvaluator()
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHUFFLE_FADE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedFraction
                shuffleIcon.color = evaluator.evaluate(t, fromGlyph, toGlyph) as Int
                circle.setColor(evaluator.evaluate(t, fromFill, toFill) as Int)
            }
            start()
        }
    }

    private fun attachGesture(
        view: View,
        tap: (() -> Unit)? = null,
        long: (() -> Unit)? = null,
        left: (() -> Unit)? = null,
        right: (() -> Unit)? = null,
        up: (() -> Unit)? = null,
        down: (() -> Unit)? = null,
        longDrag: Boolean = false,
        follow: View? = null,
    ) {
        tap?.let { action -> view.setOnClickListener { action() } }
        long?.let { action ->
            view.setOnLongClickListener {
                // TalkBack's double-tap-and-hold reaches this path; a physical
                // long press goes through the Gesture timer below.
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                action()
                true
            }
        }
        val gesture = Gesture(view, long != null, left, right, up, down, longDrag, follow)
        gestures += gesture
        view.setOnTouchListener(gesture)
    }

    private fun cancelGestures() {
        for (gesture in gestures) gesture.cancel()
        fullPanel.cancel()
        // A tap-only button hidden in the middle of a press may never get its
        // ACTION_UP; do not leave it faded.
        fullReduce.alpha = 1f
        fullHeart.alpha = 1f
        fullPlay.alpha = 1f
        fullShuffle.alpha = 1f
        playlistsButton.alpha = 1f
        searchButton.alpha = 1f
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (ready && visibility != VISIBLE) cancelGestures()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (ready && visibility != VISIBLE) cancelGestures()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (ready) cancelGestures()
    }

    /** The leaning content returns home. */
    private fun settle(view: View?) {
        view ?: return
        if (view.translationX == 0f) return
        view.animate().translationX(0f).setDuration(SETTLE_MS)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    private fun lean(view: View?, dxPx: Float, dyPx: Float) {
        view ?: return
        if (abs(dxPx) <= abs(dyPx)) {
            if (view.translationX != 0f) view.translationX = 0f
            return
        }
        view.animate().cancel()
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        view.translationX = CarGesture.follow(dxPx / density) * density
    }

    /**
     * The dot's and the bar's detector, with Android's lifecycle folded in:
     * one action at most per touch, timers removed on UP/CANCEL/hide/detach,
     * and a tap routed through performClick for accessibility and the click
     * sound.
     *
     * [longDrag]: at 550 ms the touch arms a drag instead of firing the long
     * action; moving then drags the window, and releasing without moving fires
     * the long action. [follow] leans with a horizontal finger.
     */
    private inner class Gesture(
        private val target: View,
        private val hasLong: Boolean,
        private val left: (() -> Unit)?,
        private val right: (() -> Unit)?,
        private val up: (() -> Unit)?,
        private val down: (() -> Unit)?,
        private val longDrag: Boolean = false,
        private val follow: View? = null,
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var touchActive = false
        private var tracking = false
        private var fired = false
        private var dragArmed = false
        private var dragging = false
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var lastTouchX = 0f
        private var lastTouchY = 0f

        private val longPress = Runnable {
            if (tracking && !fired) {
                if (longDrag) {
                    // Arm, do not fire: the release decides between a drag
                    // and the long action. Start from where the finger is now.
                    dragArmed = true
                    dragging = false
                    lastRawX = lastTouchX
                    lastRawY = lastTouchY
                    settle(follow)
                    target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                } else {
                    fired = true
                    target.performLongClick()
                }
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchActive = true
                    tracking = true
                    fired = false
                    dragArmed = false
                    dragging = false
                    downX = event.x
                    downY = event.y
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    lastTouchX = event.rawX
                    lastTouchY = event.rawY
                    target.alpha = PRESS_ALPHA
                    target.removeCallbacks(longPress)
                    if (hasLong) target.postDelayed(longPress, CarGesture.LONG_PRESS_MS)
                    return true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!touchActive) return false
                    // A second finger is not a one-finger gesture: drop it
                    // rather than guess. The rest of the stream is consumed so
                    // no click leaks out.
                    cancel()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!touchActive) return false
                    lastTouchX = event.rawX
                    lastTouchY = event.rawY
                    if (event.pointerCount > 1) cancel()
                    if (dragArmed) {
                        val dx = (event.rawX - lastRawX).roundToInt()
                        val dy = (event.rawY - lastRawY).roundToInt()
                        if (dx != 0 || dy != 0) {
                            if (!dragging) {
                                dragging = true
                                target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            host.moveOverlayBy(dx, dy)
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                        }
                        return true
                    }
                    if (tracking && !fired) lean(follow, event.x - downX, event.y - downY)
                    // The prototype does not cancel the long press when the
                    // finger moves, so neither do we; fired decides the rest.
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (!touchActive) return false
                    touchActive = false
                    target.removeCallbacks(longPress)
                    target.alpha = 1f
                    settle(follow)
                    if (dragArmed) {
                        dragArmed = false
                        tracking = false
                        if (dragging) {
                            dragging = false
                            host.endOverlayMove()
                        } else {
                            // Held long enough, never moved: the long action.
                            target.performLongClick()
                        }
                        return true
                    }
                    if (!tracking) {
                        fired = false
                        return true
                    }
                    tracking = false
                    if (fired) {
                        fired = false
                        return true
                    }
                    val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
                    when (CarGesture.classify((event.x - downX) / density, (event.y - downY) / density)) {
                        CarSwipe.LEFT -> left?.invoke()
                        CarSwipe.RIGHT -> right?.invoke()
                        CarSwipe.UP -> up?.invoke()
                        CarSwipe.DOWN -> down?.invoke()
                        CarSwipe.TAP -> target.performClick()
                        CarSwipe.NONE -> Unit
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    touchActive = false
                    cancel()
                    return true
                }
            }
            return false
        }

        fun cancel() {
            tracking = false
            fired = false
            dragArmed = false
            if (dragging) {
                dragging = false
                host.endOverlayMove()
            }
            target.removeCallbacks(longPress)
            target.alpha = 1f
            settle(follow)
        }
    }

    /**
     * The big card's own surface. Its buttons keep their taps; the card takes
     * the touch over (the child gets CANCEL) only once it is clearly a gesture:
     *
     * - the finger travels past the touch slop before the long press: a swipe,
     *   read at the release (left/right skip, down reduces to the bar) while the
     *   header leans with the finger;
     * - the finger is held [CarGesture.LONG_PRESS_MS] (haptic) and THEN moves
     *   past the slop: the card follows it, and the release saves the place.
     *   Held without moving, the release does nothing — the button under the
     *   finger does not fire either, since the person was asking for the drag.
     */
    private inner class SwipeCard(context: Context) : LinearLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var mode = IDLE
        private var downX = 0f
        private var downY = 0f
        private var armX = 0f
        private var armY = 0f
        private var rawX = 0f
        private var rawY = 0f
        private var lastX = 0f
        private var lastY = 0f

        private val longPress = Runnable {
            if (mode == PENDING) {
                mode = ARMED
                armX = rawX
                armY = rawY
                lastX = rawX
                lastY = rawY
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = track(ev)

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            track(ev)
            return true
        }

        /** One state machine for both paths; true = the card owns the touch now. */
        private fun track(ev: MotionEvent): Boolean {
            rawX = ev.rawX
            rawY = ev.rawY
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    removeCallbacks(longPress)
                    mode = PENDING
                    downX = ev.rawX
                    downY = ev.rawY
                    postDelayed(longPress, CarGesture.LONG_PRESS_MS)
                    return false
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    cancel()
                    return false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    when (mode) {
                        PENDING -> if (abs(dx) > slop || abs(dy) > slop) {
                            removeCallbacks(longPress)
                            mode = SWIPING
                            lean(fullText, dx, dy)
                        }
                        SWIPING -> lean(fullText, dx, dy)
                        ARMED -> if (abs(ev.rawX - armX) > slop || abs(ev.rawY - armY) > slop) {
                            mode = DRAGGING
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            moveBy()
                        }
                        DRAGGING -> moveBy()
                    }
                    return mode == SWIPING || mode == DRAGGING
                }

                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    val was = mode
                    mode = IDLE
                    settle(fullText)
                    when (was) {
                        SWIPING -> {
                            val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
                            when (val kind = CarGesture.classify(
                                (ev.rawX - downX) / density,
                                (ev.rawY - downY) / density,
                            )) {
                                CarSwipe.LEFT, CarSwipe.RIGHT -> this@CarPlayerView.swipe(kind)
                                CarSwipe.DOWN -> requestSize(CarSize.MINI)
                                else -> Unit
                            }
                        }
                        DRAGGING -> host.endOverlayMove()
                        // Held, never moved: swallow the button's click.
                        ARMED -> return true
                    }
                    return false
                }

                MotionEvent.ACTION_CANCEL -> {
                    cancel()
                    return false
                }
            }
            return false
        }

        private fun moveBy() {
            val dx = (rawX - lastX).roundToInt()
            val dy = (rawY - lastY).roundToInt()
            if (dx == 0 && dy == 0) return
            host.moveOverlayBy(dx, dy)
            lastX = rawX
            lastY = rawY
        }

        fun cancel() {
            removeCallbacks(longPress)
            if (mode == DRAGGING) host.endOverlayMove()
            mode = IDLE
            settle(fullText)
        }
    }

    // -------------------------------------------------------------- factories

    private fun label(
        value: String,
        sizeSp: Float,
        color: Int,
        display: Boolean = false,
        bold: Boolean = false,
    ): TextView = CarStyle.text(context, value, sizeSp, color, display).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.create(typeface, Typeface.BOLD)
    }

    private fun icon(name: String, sizeDp: Int, color: Int): CarIconView =
        CarIconView(context).apply {
            this.name = name
            this.sizeDp = sizeDp
            this.color = color
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    private fun iconButton(
        sizeDp: Int,
        fill: Int,
        stroke: Int,
        strokeDp: Float,
        icon: View,
        description: String,
        // The 48 dp floor (C48): the box is `touchDp`, the drawn circle keeps
        // `sizeDp` and is centred by an inset of (touchDp - sizeDp) / 2, so a
        // control under the floor grows its TARGET without changing a pixel.
        touchDp: Int = sizeDp,
        onClick: (() -> Unit)? = null,
    ): FrameLayout = FrameLayout(context).apply {
        val circle = CarStyle.roundRect(context, fill, stroke, sizeDp / 2f, strokeDp)
        val inset = dp((touchDp - sizeDp) / 2f)
        background = if (touchDp > sizeDp) InsetDrawable(circle, inset) else circle
        minimumWidth = dp(touchDp.toFloat())
        minimumHeight = dp(touchDp.toFloat())
        isClickable = true
        isFocusable = true
        contentDescription = description
        addView(icon, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        onClick?.let { action ->
            setOnClickListener { action() }
            pressFeedback(this)
        }
    }

    private fun wideButton(
        fill: Int,
        stroke: Int,
        contentColor: Int,
        iconName: String,
        title: String,
        onClick: () -> Unit,
    ): FrameLayout {
        val button = FrameLayout(context).apply {
            background = CarStyle.roundRect(context, fill, stroke, 20f, 1.5f)
            minimumHeight = dp(64f)
            isClickable = true
            isFocusable = true
            contentDescription = title
            setOnClickListener { onClick() }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val glyph = icon(iconName, 24, contentColor)
        val text = label(title, 19f, contentColor, bold = true)
        row.addView(
            glyph,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10f) },
        )
        row.addView(text, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        button.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        pressFeedback(button)
        return button
    }

    /**
     * The prototype's press state is not drawn in the mockup; Android needs
     * one. The listener returns false so the normal click (sound, TalkBack)
     * still runs.
     */
    private fun pressFeedback(view: View) {
        view.setOnTouchListener { target, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> target.alpha = PRESS_ALPHA
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> target.alpha = 1f
            }
            false
        }
    }

    private fun dp(value: Float): Int = CarStyle.dp(context, value)

    private fun veil(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun updateBarDescription() {
        val action = if (shownPlaying) "mettre en pause" else "lire"
        val inverted = host.prefs.invertSwipe
        val leftTitle = if (inverted) "le titre précédent" else "le titre suivant"
        val rightTitle = if (inverted) "le titre suivant" else "le titre précédent"
        barPanel.contentDescription =
            "${shownTitle.orEmpty()}. Barre : toucher pour $action, glisser à gauche pour $leftTitle, " +
                "à droite pour $rightTitle, vers le haut pour développer, vers le bas pour réduire en point."
    }

    private fun updateUltraDescription() {
        val action = if (shownPlaying) "mettre en pause" else "lire"
        val inverted = host.prefs.invertSwipe
        val leftTitle = if (inverted) "le titre précédent" else "le titre suivant"
        val rightTitle = if (inverted) "le titre suivant" else "le titre précédent"
        val description =
            "Sillon : toucher pour $action, glisser à gauche pour $leftTitle, " +
                "à droite pour $rightTitle, vers le haut pour développer, " +
                "appui long pour réduire en barre."
        if (description != shownUltraDescription) {
            shownUltraDescription = description
            ultraPanel.contentDescription = description
        }
    }

    /**
     * A horizontal row of fixed-size controls that behaves like the prototype's
     * flex row: space-between while the controls fit, proportional shrink when
     * they do not, and a 56 dp floor unless the overlay is narrower than
     * five targets (then it scales evenly — there is no room left to protect).
     */
    private class SpaceBetweenRow(
        context: Context,
        private val minTargetDp: Int,
    ) : ViewGroup(context) {

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val children = visibleChildren()
            if (children.isEmpty()) {
                setMeasuredDimension(
                    resolveSize(paddingLeft + paddingRight, widthMeasureSpec),
                    resolveSize(paddingTop + paddingBottom, heightMeasureSpec),
                )
                return
            }

            val desired = IntArray(children.size) { index ->
                children[index].layoutParams.width.coerceAtLeast(0)
            }
            val available = when (MeasureSpec.getMode(widthMeasureSpec)) {
                MeasureSpec.UNSPECIFIED -> desired.sum()
                else -> (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
                    .coerceAtLeast(0)
            }
            val widths = fit(desired, available)

            var rowHeight = 0
            for (index in children.indices) {
                val height = children[index].layoutParams.height.coerceAtLeast(0)
                children[index].measure(
                    MeasureSpec.makeMeasureSpec(
                        widths[index].roundToInt().coerceAtLeast(0),
                        MeasureSpec.EXACTLY,
                    ),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
                )
                rowHeight = maxOf(rowHeight, height)
            }

            setMeasuredDimension(
                resolveSize(available + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(rowHeight + paddingTop + paddingBottom, heightMeasureSpec),
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val children = visibleChildren()
            if (children.isEmpty()) return
            var total = 0f
            for (child in children) total += child.measuredWidth
            val gap = if (children.size > 1) {
                ((width - paddingLeft - paddingRight - total) / (children.size - 1))
                    .coerceAtLeast(0f)
            } else {
                0f
            }
            val innerHeight = height - paddingTop - paddingBottom
            var x = paddingLeft.toFloat()
            for (child in children) {
                val childHeight = child.measuredHeight
                val top = paddingTop + (innerHeight - childHeight) / 2
                val left = x.roundToInt()
                child.layout(left, top, left + child.measuredWidth, top + childHeight)
                x += child.measuredWidth + gap
            }
        }

        override fun generateDefaultLayoutParams(): ViewGroup.LayoutParams =
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        private fun visibleChildren(): List<View> {
            val out = ArrayList<View>(childCount)
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                if (child.visibility != GONE) out.add(child)
            }
            return out
        }

        private fun fit(desired: IntArray, available: Int): FloatArray {
            val widths = FloatArray(desired.size) { desired[it].toFloat() }
            val total = desired.sum()
            if (total <= available || total == 0) return widths

            val minTargetPx = CarStyle.dp(context, minTargetDp.toFloat())
            if (available < desired.size * minTargetPx) {
                val scale = available.toFloat() / total.toFloat()
                for (index in desired.indices) widths[index] = desired[index].toFloat() * scale
                return widths
            }
            val minTarget = minTargetPx.toFloat()

            val locked = BooleanArray(desired.size)
            var free = available.toFloat()
            var remainingDesired = total.toFloat()
            var unlocked = desired.size
            var changed = true

            while (changed && unlocked > 0) {
                changed = false
                if (remainingDesired <= 0f) break
                val scale = free / remainingDesired
                for (index in desired.indices) {
                    if (locked[index]) continue
                    val candidate = desired[index].toFloat() * scale
                    if (candidate < minTarget) {
                        widths[index] = minTarget
                        locked[index] = true
                        free -= minTarget
                        remainingDesired -= desired[index].toFloat()
                        unlocked--
                        changed = true
                    }
                }
                if (!changed) {
                    for (index in desired.indices) {
                        if (!locked[index]) widths[index] = desired[index].toFloat() * scale
                    }
                }
            }
            return widths
        }
    }
}
