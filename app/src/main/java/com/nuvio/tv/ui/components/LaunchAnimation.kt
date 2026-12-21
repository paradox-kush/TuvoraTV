package com.nuvio.tv.ui.components

import android.graphics.PixelFormat
import android.os.Build
import android.view.SurfaceView
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val IconSize = 288.dp
private val OpeningSize = 220.dp
private val WordmarkSize = 352.dp
private val SpinnerOffset = 96.dp
private const val OPENING_HOLD_MS = 350L
private const val WORDMARK_REVEAL = LaunchIntroPolicy.WORDMARK_REVEAL_PROGRESS

internal class LaunchAnimationState(@param:RawRes val resource: Int, @param:DrawableRes val icon: Int) {
    val windowEntered = CompletableDeferred<Unit>()
    var playing by mutableStateOf(true)
}

/**
 * The launch splash (DR-63). Once its surface shows the first frame, [LaunchAnimationPlayer] draws everything:
 * the intro, then the glow loop as the only loading cue, and the fade-out when [fadingOut] turns true, on
 * whatever frame it is on. The Compose icon below is only visible before that; the Compose spinner only if the
 * animation fails to load (no animation plays, so the standard indicator shows).
 */
@Composable
internal fun LaunchAnimation(state: LaunchAnimationState, fadingOut: Boolean, modifier: Modifier = Modifier) {
    val appContext = LocalContext.current.applicationContext
    val surfaceSupported by produceState<Boolean?>(null) {
        value = withContext(Dispatchers.Default) { LaunchAnimationGpu.surfaceSupported(appContext) }
    }
    when (surfaceSupported) {
        true -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SurfaceLaunchAnimation(state, fadingOut, modifier)
        } else {
            WindowLaunchAnimation(state, modifier)
        }
        false -> WindowLaunchAnimation(state, modifier)
        null -> Box(
            modifier = modifier.fillMaxSize().background(colorResource(R.color.splash_background)),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(state.icon),
                contentDescription = stringResource(R.string.cd_nuvio_logo),
                modifier = Modifier.size(IconSize)
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
@Composable
private fun SurfaceLaunchAnimation(state: LaunchAnimationState, fadingOut: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val background = colorResource(R.color.splash_background)
    val density = LocalDensity.current
    var surfaceShowing by remember { mutableStateOf(false) }
    var surfaceFailed by remember { mutableStateOf(false) }
    val player = remember(state) {
        LaunchAnimationPlayer(
            context = context,
            resource = state.resource,
            background = background.toArgb(),
            sizePx = with(density) { WordmarkSize.roundToPx() },
            openingScale = OpeningSize / WordmarkSize,
            revealFraction = WORDMARK_REVEAL,
            onFirstFrame = { surfaceShowing = true }
        )
    }
    DisposableEffect(player) {
        LaunchAnimationGpu.markSurfaceStarted(context.applicationContext)
        onDispose {
            player.release()
            LaunchAnimationGpu.markSurfaceFinished(context.applicationContext)
            state.playing = false
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state, lifecycle) {
        lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
        val opening = launch {
            withFrameNanos { }
            delay(OPENING_HOLD_MS)
        }
        withTimeoutOrNull(500) { state.windowEntered.await() }
        val duration = player.prepared.await()
        opening.join()
        if (duration != null) {
            val finished = CompletableDeferred<Unit>()
            player.play(duration) { finished.complete(Unit) }
            finished.await()
        } else {
            surfaceFailed = true
        }
        state.playing = false
    }
    LaunchedEffect(fadingOut) {
        // Content won (DR-63): leave now, mid-intro or mid-loop. The intro no longer holds input either.
        if (fadingOut) {
            player.fadeOut()
            state.playing = false
        }
    }

    // Compose must stay transparent under a visible surface, or the overlay's own fade would
    // darken Home twice while the surface fades out.
    val composeSplash = !surfaceShowing || surfaceFailed
    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (composeSplash) Modifier.background(background) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        if (composeSplash) {
            Image(
                painter = painterResource(state.icon),
                contentDescription = stringResource(R.string.cd_nuvio_logo),
                modifier = Modifier.size(IconSize)
            )
        }
        if (!surfaceFailed) {
            AndroidView(
                factory = { viewContext ->
                    SurfaceView(viewContext).apply {
                        setZOrderOnTop(true)
                        holder.setFormat(PixelFormat.TRANSLUCENT)
                        holder.addCallback(player)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }
        AnimatedVisibility(
            visible = surfaceFailed && !state.playing,
            modifier = Modifier.offset(y = SpinnerOffset),
            enter = fadeIn(tween(delayMillis = 400))
        ) {
            LoadingIndicator(modifier = Modifier.size(NuvioTheme.spacing.xxxl))
        }
    }
}

@Composable
private fun WindowLaunchAnimation(state: LaunchAnimationState, modifier: Modifier) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val sizePx = with(density) { WordmarkSize.roundToPx() }
    val loaded = remember(state) { CompletableDeferred<LottieComposition?>() }
    var composition by remember(state) { mutableStateOf<LottieComposition?>(null) }
    LaunchedEffect(state) {
        val result = withContext(Dispatchers.IO) {
            runCatching { LottieCompositionFactory.fromRawResSync(context.applicationContext, state.resource, null).value }
                .getOrNull()
        }
        composition = result
        loaded.complete(result)
    }
    val drawable = remember(composition, sizePx) {
        composition?.let { loadedComposition ->
            LottieDrawable().apply {
                setComposition(loadedComposition)
                setBounds(0, 0, sizePx, sizePx)
            }
        }
    }
    val progress = remember(state) { Animatable(0f) }
    val started by remember(state) { derivedStateOf { progress.value > 0f } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state, lifecycle) {
        lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
        val opening = launch {
            withFrameNanos { }
            delay(OPENING_HOLD_MS)
        }
        withTimeoutOrNull(500) { state.windowEntered.await() }
        val loadedComposition = loaded.await()
        opening.join()
        if (loadedComposition == null) {
            state.playing = false
            return@LaunchedEffect
        }
        progress.animateTo(
            LaunchIntroPolicy.INTRO_END_PROGRESS,
            tween(LaunchIntroPolicy.INTRO_MILLIS, easing = LinearEasing)
        )
        state.playing = false
        // DR-63: still loading, so loop until the splash leaves composition. Frame 156 equals frame 60.
        while (true) {
            progress.snapTo(LaunchIntroPolicy.INTRO_END_PROGRESS)
            progress.animateTo(1f, tween(LaunchIntroPolicy.LOOP_MILLIS, easing = LinearEasing))
        }
    }
    DisposableEffect(state) { onDispose { state.playing = false } }

    Box(
        modifier = modifier.fillMaxSize().background(colorResource(R.color.splash_background)),
        contentAlignment = Alignment.Center
    ) {
        val lottie = drawable
        if (lottie == null || !started) {
            Image(
                painter = painterResource(state.icon),
                contentDescription = stringResource(R.string.cd_nuvio_logo),
                modifier = Modifier.size(IconSize)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(WordmarkSize)
                    .graphicsLayer {
                        val reveal = (progress.value / WORDMARK_REVEAL).coerceIn(0f, 1f)
                        val scale = lerp(OpeningSize / WordmarkSize, 1f, EaseInOut.transform(reveal))
                        scaleX = scale
                        scaleY = scale
                    }
                    .drawBehind {
                        drawIntoCanvas { canvas ->
                            lottie.progress = progress.value
                            lottie.draw(canvas.nativeCanvas)
                        }
                    }
            )
        }
        // The loop is the loading cue; the indicator shows only when the animation failed to load.
        AnimatedVisibility(
            visible = composition == null && !state.playing,
            modifier = Modifier.offset(y = SpinnerOffset),
            enter = fadeIn(tween(delayMillis = 400))
        ) {
            LoadingIndicator(modifier = Modifier.size(NuvioTheme.spacing.xxxl))
        }
    }
}
