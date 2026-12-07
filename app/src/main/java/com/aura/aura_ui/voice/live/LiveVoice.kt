package com.aura.aura_ui.voice.live

import android.content.Context
import android.util.Base64
import android.util.Log
import com.aura.aura_ui.agent.voice.vad.SpeechEvent
import com.aura.aura_ui.audio.PcmStreamPlayer
import com.aura.aura_ui.voice.CommAudio
import com.aura.aura_ui.voice.MicStream
import com.aura.aura_ui.voice.VoiceIo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Gemini 3.8 Live as AURA's ears and mouth ([VoiceIo]): the person's speech becomes text for
 * AgentCore, and AgentCore's words become speech. Live decides nothing.
 *
 * - Contract: [open] connects with the user's key and waits for `setupComplete`. Audio is played
 *   only while a [say] is being answered (the output gate): anything Live volunteers on its own is
 *   dropped, so even a talkative model can never put words in AURA's mouth. An utterance is final
 *   when speech has ended (Silero's local end, or the server's) and no transcript has arrived for
 *   [SETTLE_MS].
 * - Fails: a setup the server rejects is retried once without optional fields (custom vocabulary).
 *   A dropped link reconnects with the session handle, backing off; after [MAX_DROPS] in a row
 *   [VoiceIo.Listener.onTrouble] is told and the voice stays closed.
 * - Reads/Writes: `wss://generativelanguage.googleapis.com` with the user's key; the speaker and
 *   microphone in communication mode ([CommAudio]).
 */
class LiveVoice(
    private val context: Context,
    private val apiKey: String,
    private val voiceName: String,
    private val vocabulary: () -> List<String>,
    private val scope: CoroutineScope,
    private val listener: VoiceIo.Listener,
    private val modelName: String = LiveWire.MODEL,
    private val systemInstruction: String? = null,
    private val directConversation: Boolean = false,
    private val manageCommAudio: Boolean = true,
    private val micAudioSource: Int = android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    private val audioUsageOverride: Int? = null,
    private val onMicCaptureBlocked: ((reason: String) -> Unit)? = null,
) : VoiceIo {

    private var ws: WebSocket? = null

    /** Bumped per connection; frames from an older socket are ignored. */
    private val generation = AtomicInteger()

    @Volatile private var closed = false
    @Volatile private var setup = CompletableDeferred<Boolean>()
    @Volatile private var setupCompleted = false
    @Volatile private var resumeHandle: String? = null
    @Volatile private var fullSetup = true
    @Volatile private var drops = 0
    private val reconnectingFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var reconnectWhenIdle = false

    private val mic = MicStream(
        context = context,
        scope = scope,
        onChunk = ::onMic,
        segmenterConfig = com.aura.aura_ui.agent.voice.vad.SegmenterConfig(
            startThreshold = 0.50f,
            endThreshold = 0.34f,
            minSpeechMs = 96,
            silenceEndMs = 980,
        ),
        audioSource = micAudioSource,
    )
    @Volatile override var listening = false
        private set
    @Volatile private var sentAudio = false
    @Volatile private var receivedAnyMicChunk = false
    private var micHealthJob: Job? = null

    // ── mouth ──
    private val player = PcmStreamPlayer(audioUsageOverride = audioUsageOverride)
    private val queue = ConcurrentLinkedQueue<ByteArray>()
    private val drainLock = Any()
    private var drainJob: Job? = null
    private var sayWatchdog: Job? = null

    /** True from [say] until that reply has played out or been cut: the output gate. */
    @Volatile private var answering = false
    @Volatile private var replyAudioReceived = false

    /** The server has finished generating the reply being played. */
    @Volatile private var replyGenerated = false
    @Volatile private var sayStartedAtMs = 0L
    @Volatile private var playbackStartedAtMs = 0L
    @Volatile private var lastSpeakerRms = 0f
    @Volatile private var bargeInConfirmedInTurn = false
    private val replyGen = AtomicInteger(0)
    private val spokenWords = StringBuilder()
    private val pendingSayChunks = ConcurrentLinkedQueue<String>()
    @Volatile private var sayStreamCompleted = true
    @Volatile private var arbiterToken: Long = 0L

    override val speaking: Boolean get() = answering

    // ── ears ──
    private val heard = StringBuilder()
    @Volatile private var partial = ""
    private var settleJob: Job? = null
    private var noiseIdleJob: Job? = null
    private var maxSpeechJob: Job? = null
    private val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_CHUNKS + 1)
    private val bargeInPreRoll = ArrayDeque<ByteArray>(PRE_ROLL_CHUNKS + 1)
    private val bargeInGate = com.aura.aura_ui.voice.BargeInGate()
    @Volatile private var speechActive = false
    @Volatile private var speechEnded = false

    override suspend fun open(): Boolean {
        if (manageCommAudio) CommAudio.enter(context)
        if (connectAndAwait()) return true
        if (fullSetup && !closed) {
            Log.w(TAG, "setup refused with optional fields; retrying the minimal setup")
            fullSetup = false
            if (connectAndAwait()) return true
        }
        listener.onTrouble("Couldn't reach Gemini Live. Check the internet and your Gemini key.")
        return false
    }

    private suspend fun connectAndAwait(): Boolean {
        connect()
        return withTimeoutOrNull(SETUP_TIMEOUT_MS) { setup.await() } == true
    }

    private fun connect() {
        val gen = generation.incrementAndGet()
        setupCompleted = false
        setup = CompletableDeferred()
        ws?.close(1000, "replaced")
        val request = Request.Builder().url("${LiveWire.ENDPOINT}?key=$apiKey").build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val vocab = if (fullSetup) runCatching(vocabulary).getOrDefault(emptyList()) else emptyList()
                webSocket.send(
                    LiveWire.setup(
                        LiveWire.Setup(
                            voice = voiceName,
                            vocabulary = vocab,
                            resumeHandle = resumeHandle,
                            full = fullSetup,
                            systemInstruction = systemInstruction,
                            model = modelName,
                        ),
                    ),
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) = frame(gen, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = frame(gen, bytes.utf8())

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "closing code=$code reason=$reason")
                webSocket.close(code, null)
                dropped(gen)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(gen)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failed: ${t.message} http=${response?.code}")
                dropped(gen)
            }
        })
    }

    private fun frame(gen: Int, text: String) {
        if (gen != generation.get() || closed) return
        for (event in LiveWire.parse(text)) onEvent(event)
    }

    private fun onEvent(event: LiveEvent) {
        when (event) {
            LiveEvent.SetupComplete -> {
                setupCompleted = true
                drops = 0
                setup.complete(true)
                listener.onReconnected()
            }
            is LiveEvent.Audio -> {
                if (directConversation && !answering) {
                    beginDirectSpeakingTurn()
                }
                if (answering) {
                    replyAudioReceived = true
                    queue.add(event.pcm24k)
                    listener.onSpeakingProgress()
                    ensureDrain()
                }
            }
            is LiveEvent.HeardPartial -> if ((listening || speechEnded) && (!answering || bargeInConfirmedInTurn)) {
                partial = event.text
                val partialFull = synchronized(heard) { (heard.toString() + event.text).trim() }
                listener.onHearing(partialFull)
                if (speechEnded) armSettle()
            }
            is LiveEvent.Heard -> if ((listening || speechEnded) && (!answering || bargeInConfirmedInTurn)) {
                val full = synchronized(heard) {
                    heard.append(event.text)
                    heard.toString().trim()
                }
                partial = ""
                listener.onHearing(full)
                if (speechEnded) armSettle()
            }
            is LiveEvent.Spoken -> if (answering || directConversation) {
                replyAudioReceived = true
                spokenWords.append(event.text)
                listener.onSpeaking(spokenWords.toString().trim())
                listener.onSpeakingProgress()
            }
            LiveEvent.Interrupted -> if (answering) {
                // Only accept Gemini Live server-side barge-in if audio actually started and settled
                // and local sustained user speech confirmed barge-in (prevents speaker echo truncation!).
                val settled = playbackStartedAtMs > 0L && (System.currentTimeMillis() - playbackStartedAtMs) >= 1_200L
                if (replyAudioReceived && (bargeInConfirmedInTurn || (settled && speechActive))) {
                    listener.onBargeInEvaluated(true, "server_interrupted_confirmed")
                    cutReply(reason = "server_interrupted")
                } else {
                    listener.onBargeInEvaluated(false, "ignored_unconfirmed_server_interrupt")
                }
            }
            LiveEvent.GenerationComplete, LiveEvent.TurnComplete -> {
                if (answering) {
                    // Ignore late TurnComplete frames from a preceding mic turn before SAY audio arrives.
                    if (replyAudioReceived) {
                        replyGenerated = true
                        ensureDrain()
                    }
                } else if (!speechActive && (synchronized(heard) { heard.isNotEmpty() } || partial.isNotEmpty())) {
                    // User's buffered spoken turn completed on the server while mic already ended speech.
                    speechEnded = true
                    armSettle()
                }
                if (reconnectWhenIdle && !answering) reconnectNow()
            }
            is LiveEvent.UserActivity -> {
                if (!answering && listening) {
                    listener.onUserSpeech(event.started)
                    if (!event.started) {
                        if (!speechActive) {
                            speechEnded = true
                            armSettle()
                        }
                    } else {
                        speechEnded = false
                        settleJob?.cancel()
                    }
                }
            }
            is LiveEvent.Resumption -> if (event.resumable && event.handle != null) resumeHandle = event.handle
            is LiveEvent.GoAway -> {
                Log.i(TAG, "goAway, ${event.timeLeftMs} ms left; reconnecting at the next quiet moment")
                if (answering) reconnectWhenIdle = true else reconnectNow()
            }
            is LiveEvent.Usage -> Unit
            is LiveEvent.Unknown -> Log.d(TAG, "unparsed frame: ${event.raw}")
        }
    }

    // ── ears ──

    private fun onMic(pcm: ByteArray, events: List<SpeechEvent>, level: Float) {
        receivedAnyMicChunk = true
        if (!answering) listener.onLevel(level)

        // While Zara is speaking, NEVER cut playback or forward mic audio to Gemini Live on raw
        // unconfirmed 96ms speaker echo leaks. Buffer candidate speech locally and interrupt ONLY
        // when BargeInGate confirms sustained human speech (~380 ms above adaptive echo floor).
        if (answering) {
            for (e in events) when (e) {
                SpeechEvent.SpeechStart -> speechActive = true
                SpeechEvent.SpeechEnd -> {
                    speechActive = false
                    bargeInGate.reset()
                }
            }
            synchronized(bargeInPreRoll) {
                bargeInPreRoll.addLast(pcm)
                while (bargeInPreRoll.size > PRE_ROLL_CHUNKS) bargeInPreRoll.removeFirst()
            }
            val vadCandidate = speechActive || events.any { it is SpeechEvent.SpeechStart }
            val decision = bargeInGate.evaluate(
                nowMs = System.currentTimeMillis(),
                isSpeaking = true,
                sayStartedAtMs = sayStartedAtMs,
                playbackStartedAtMs = playbackStartedAtMs,
                vadSpeechActive = vadCandidate,
                micRms = level,
                recentSpeakerRms = lastSpeakerRms,
            )
            if (!decision.confirmed) {
                if (events.any { it is SpeechEvent.SpeechStart }) {
                    listener.onBargeInEvaluated(false, decision.reason)
                }
                return
            }

            // Confirmed genuine human barge-in! Stop Zara cleanly and flush buffered speech chunks.
            bargeInConfirmedInTurn = true
            listener.onBargeInEvaluated(true, decision.reason)
            cutReply(notify = true, reason = "confirmed_barge_in")
            speechActive = true
            speechEnded = false
            settleJob?.cancel()
            armMaxSpeech()
            listener.onUserSpeech(true)
            if (listening) {
                val buffered = synchronized(bargeInPreRoll) {
                    val copy = bargeInPreRoll.toList()
                    bargeInPreRoll.clear()
                    copy
                }
                for (chunk in buffered) {
                    ws?.send(LiveWire.audio(Base64.encodeToString(chunk, Base64.NO_WRAP)))
                    sentAudio = true
                }
            }
            return
        }

        for (e in events) when (e) {
            SpeechEvent.SpeechStart -> {
                speechActive = true
                speechEnded = false
                settleJob?.cancel()
                noiseIdleJob?.cancel()
                armMaxSpeech()
                listener.onUserSpeech(true)
                if (listening) {
                    val buffered = synchronized(preRoll) {
                        val copy = preRoll.toList()
                        preRoll.clear()
                        copy
                    }
                    for (chunk in buffered) {
                        ws?.send(LiveWire.audio(Base64.encodeToString(chunk, Base64.NO_WRAP)))
                        sentAudio = true
                    }
                }
            }
            SpeechEvent.SpeechEnd -> {
                speechActive = false
                maxSpeechJob?.cancel()
                listener.onUserSpeech(false)
                speechEnded = true
                // Hybrid detection: close the turn on the server now rather than after its own silence.
                scope.launch {
                    delay(STREAM_END_DELAY_MS)
                    if (speechEnded && listening && !answering) ws?.send(LiveWire.audioStreamEnd())
                }
                armSettle()
            }
        }
        if (!listening) return
        if (!speechActive) {
            // Buffer a short pre-roll for attack syllables, without streaming ambient noise to Gemini Live.
            synchronized(preRoll) {
                preRoll.addLast(pcm)
                while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
            }
            return
        }
        if (setupCompleted) {
            ws?.send(LiveWire.audio(Base64.encodeToString(pcm, Base64.NO_WRAP)))
            sentAudio = true
        }
    }

    private fun armMaxSpeech() {
        maxSpeechJob?.cancel()
        maxSpeechJob = scope.launch {
            delay(MAX_SPEECH_MS)
            if (speechActive && listening) {
                Log.w(TAG, "Max speech duration reached in noisy env; closing turn")
                speechActive = false
                speechEnded = true
                listener.onUserSpeech(false)
                if (setupCompleted) ws?.send(LiveWire.audioStreamEnd())
                armSettle()
            }
        }
    }

    private fun armNoiseIdle() {
        // Unlimited active listening: Live mode stays listening until user says "Standby" or taps pause.
        noiseIdleJob?.cancel()
        noiseIdleJob = null
    }

    /** Finalize the utterance once transcripts have stopped arriving. */
    private fun armSettle() {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(SETTLE_MS)
            val text = synchronized(heard) {
                val all = (heard.toString() + partial).trim()
                heard.setLength(0)
                all
            }
            partial = ""
            if (text.isNotEmpty()) listener.onHeard(text)
        }
    }

    override fun listen(on: Boolean) {
        if (closed || on == listening) return
        listening = on
        if (on) {
            settleJob?.cancel()
            micHealthJob?.cancel()
            receivedAnyMicChunk = false
            synchronized(heard) { heard.setLength(0) }
            partial = ""
            speechActive = false
            speechEnded = false
            synchronized(preRoll) { preRoll.clear() }
            if (manageCommAudio) CommAudio.enter(context)
            if (!mic.start()) {
                listening = false
                onMicCaptureBlocked?.invoke("AudioRecord refused microphone initialization")
                listener.onTrouble("Microphone permission or audio capture is unavailable.")
                return
            }
            if (onMicCaptureBlocked != null) {
                micHealthJob = scope.launch {
                    delay(4_000L)
                    if (listening && !closed && !receivedAnyMicChunk) {
                        onMicCaptureBlocked.invoke("Zero audio frames captured from mic during call")
                    }
                }
            }
            armNoiseIdle()
        } else {
            micHealthJob?.cancel()
            noiseIdleJob?.cancel()
            maxSpeechJob?.cancel()
            speechActive = false
            speechEnded = false
            synchronized(preRoll) { preRoll.clear() }
            mic.stop()
            settleJob?.cancel()
            synchronized(heard) { heard.setLength(0) }
            partial = ""
            if (sentAudio && setupCompleted) ws?.send(LiveWire.audioStreamEnd())
            sentAudio = false
            listener.onLevel(0f)
        }
    }

    // ── mouth ──

    /** Send a direct non-prefixed turn to Gemini Live (used in direct conversational call mode). */
    fun sendConversationTurn(promptText: String) {
        if (closed || promptText.isBlank()) return
        scope.launch {
            if (!setupCompleted) {
                val ready = withTimeoutOrNull(SETUP_TIMEOUT_MS) { setup.await() } == true
                if (!ready || closed) return@launch
            }
            ws?.send(LiveWire.promptTurn(promptText))
        }
    }

    private fun beginDirectSpeakingTurn() {
        val tok = com.aura.aura_ui.zara.ZaraVoiceArbiter.acquire(
            com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.GEMINI_LIVE,
        ) {
            if (answering) cutReply(notify = false, reason = "preempted_by_arbiter")
        }
        arbiterToken = tok
        replyGen.incrementAndGet()
        synchronized(drainLock) { queue.clear() }
        replyAudioReceived = false
        replyGenerated = false
        bargeInConfirmedInTurn = false
        lastSpeakerRms = 0f
        playbackStartedAtMs = 0L
        sayStartedAtMs = System.currentTimeMillis()
        spokenWords.setLength(0)
        answering = true
        sayStreamCompleted = true
        sayWatchdog?.cancel()
    }

    override fun say(text: String) {
        if (closed || text.isBlank()) return
        if (answering) cutReply(notify = false, reason = "superseded_by_new_say")
        pendingSayChunks.clear()
        sayStreamCompleted = true
        spokenWords.setLength(0)
        bargeInGate.reset()
        synchronized(bargeInPreRoll) { bargeInPreRoll.clear() }
        playbackStartedAtMs = 0L
        sayStartedAtMs = System.currentTimeMillis()
        dispatchSaySegment(text)
    }

    override fun sayChunk(text: String, flush: Boolean) {
        if (closed || text.isBlank()) return
        if (flush || !answering) {
            if (answering) cutReply(notify = false, reason = "superseded_by_stream_say")
            pendingSayChunks.clear()
            sayStreamCompleted = false
            spokenWords.setLength(0)
            bargeInGate.reset()
            synchronized(bargeInPreRoll) { bargeInPreRoll.clear() }
            playbackStartedAtMs = 0L
            sayStartedAtMs = System.currentTimeMillis()
            dispatchSaySegment(text)
        } else {
            pendingSayChunks.add(text.trim())
            listener.onSpeakingProgress()
        }
    }

    override fun finishSayStream() {
        sayStreamCompleted = true
        if (!answering && pendingSayChunks.isEmpty() && !closed) {
            listener.onSpokenWithReason(true, "empty_stream_finish")
        }
    }

    private fun dispatchSaySegment(text: String) {
        val myToken = com.aura.aura_ui.zara.ZaraVoiceArbiter.acquire(
            com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.GEMINI_LIVE,
        ) {
            if (answering) cutReply(notify = false, reason = "preempted_by_arbiter")
        }
        arbiterToken = myToken
        val myGen = replyGen.incrementAndGet()
        synchronized(drainLock) { queue.clear() }
        replyAudioReceived = false
        replyGenerated = false
        bargeInConfirmedInTurn = false
        lastSpeakerRms = 0f
        answering = true
        sayWatchdog?.cancel()
        sayWatchdog = scope.launch {
            if (!setupCompleted) {
                val ready = withTimeoutOrNull(SETUP_TIMEOUT_MS) { setup.await() } == true
                if (!ready || !answering || myGen != replyGen.get() || closed) {
                    if (answering && myGen == replyGen.get()) {
                        answering = false
                        pendingSayChunks.clear()
                        sayStreamCompleted = true
                        com.aura.aura_ui.zara.ZaraVoiceArbiter.release(
                            myToken,
                            com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.GEMINI_LIVE,
                        )
                        listener.onSpokenWithReason(false, "live_say_setup_timeout")
                    }
                    return@launch
                }
            }
            ws?.send(LiveWire.say(text))
            delay(SAY_TIMEOUT_MS)
            if (answering && myGen == replyGen.get() && !replyAudioReceived && playbackStartedAtMs == 0L) {
                Log.w(TAG, "no audio for a SAY in ${SAY_TIMEOUT_MS} ms")
                answering = false
                pendingSayChunks.clear()
                sayStreamCompleted = true
                com.aura.aura_ui.zara.ZaraVoiceArbiter.release(
                    myToken,
                    com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.GEMINI_LIVE,
                )
                listener.onSpokenWithReason(false, "live_say_no_audio_timeout")
            }
        }
    }

    override fun stopSpeaking() {
        if (answering || pendingSayChunks.isNotEmpty()) cutReply(reason = "explicit_stop_speaking")
    }

    private fun cutReply(notify: Boolean = true, reason: String = "interrupted") {
        answering = false
        pendingSayChunks.clear()
        sayStreamCompleted = true
        replyGen.incrementAndGet()
        sayWatchdog?.cancel()
        bargeInGate.reset()
        synchronized(drainLock) {
            queue.clear()
            drainJob?.cancel()
            drainJob = null
            player.interrupt()
        }
        val tok = arbiterToken
        arbiterToken = 0L
        if (tok != 0L) {
            com.aura.aura_ui.zara.ZaraVoiceArbiter.release(
                tok,
                com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.GEMINI_LIVE,
            )
        }
        playbackStartedAtMs = 0L
        lastSpeakerRms = 0f
        listener.onLevel(0f)
        if (notify) listener.onSpokenWithReason(false, reason)
    }

    /** One writer to the speaker. Chains queued streamed sentences seamlessly before releasing SPEAKING. */
    private fun ensureDrain() {
        synchronized(drainLock) {
            if (drainJob?.isActive == true) return
            val capturedToken = arbiterToken
            var myGen = replyGen.get()
            drainJob = scope.launch(Dispatchers.IO) {
                if (!player.start()) {
                    cutReply(notify = true, reason = "audio_track_start_failed")
                    return@launch
                }
                if (playbackStartedAtMs == 0L) playbackStartedAtMs = System.currentTimeMillis()
                var starvedMs = 0L
                while (isActive && answering && myGen == replyGen.get()) {
                    val chunk = queue.poll()
                    if (chunk != null) {
                        starvedMs = 0L
                        val rms = MicStream.level(chunk, chunk.size)
                        lastSpeakerRms = lastSpeakerRms * 0.6f + rms * 0.4f
                        listener.onLevel(rms)
                        listener.onSpeakingProgress()
                        if (!player.writeChunk(chunk)) break
                    } else if (replyGenerated) {
                        val nextBatch = buildString {
                            while (true) {
                                val next = pendingSayChunks.poll() ?: break
                                if (isNotEmpty()) append(' ')
                                append(next)
                            }
                        }
                        if (nextBatch.isNotEmpty() && setupCompleted) {
                            // Continue the active speaking session cleanly inside the same writer coroutine.
                            myGen = replyGen.incrementAndGet()
                            replyAudioReceived = false
                            replyGenerated = false
                            starvedMs = 0L
                            sayWatchdog?.cancel()
                            val expectedGen = myGen
                            ws?.send(LiveWire.say(nextBatch))
                            sayWatchdog = scope.launch {
                                delay(SAY_TIMEOUT_MS)
                                if (answering && expectedGen == replyGen.get() && !replyAudioReceived) {
                                    Log.w(TAG, "no audio for chained SAY chunk in ${SAY_TIMEOUT_MS} ms")
                                    cutReply(reason = "live_say_no_audio_timeout")
                                }
                            }
                            listener.onSpeakingProgress()
                            continue
                        } else if (!sayStreamCompleted) {
                            if (starvedMs >= STARVE_GIVE_UP_MS) break
                            delay(POLL_MS)
                            starvedMs += POLL_MS
                        } else {
                            break
                        }
                    } else {
                        if (starvedMs >= STARVE_GIVE_UP_MS) break
                        delay(POLL_MS)
                        starvedMs += POLL_MS
                    }
                }
                if (!answering || myGen != replyGen.get()) return@launch
                if (queue.isNotEmpty()) {
                    synchronized(drainLock) {
                        drainJob = null
                    }
                    ensureDrain()
                    return@launch
                }
                // Wait cleanly for kernel AudioTrack hardware buffer to finish playing before releasing SPEAKING.
                val remMs = player.remainingPlaybackMs().coerceIn(0L, MAX_HARDWARE_DRAIN_MS)
                val drainDeadline = System.currentTimeMillis() + remMs + TAIL_MS
                while (isActive && answering && myGen == replyGen.get() && System.currentTimeMillis() < drainDeadline) {
                    if (player.remainingPlaybackMs() <= 20L && System.currentTimeMillis() >= drainDeadline - TAIL_MS) break
                    delay(20L)
                }
                if (!answering || myGen != replyGen.get()) return@launch
                player.stop()
                answering = false
                sayWatchdog?.cancel()
                playbackStartedAtMs = 0L
                lastSpeakerRms = 0f
                bargeInGate.reset()
                if (arbiterToken == capturedToken) arbiterToken = 0L
                if (capturedToken != 0L) {
                    com.aura.aura_ui.zara.ZaraVoiceArbiter.release(
                        capturedToken,
                        com.aura.aura_ui.zara.ZaraVoiceArbiter.Channel.GEMINI_LIVE,
                    )
                }
                listener.onLevel(0f)
                listener.onSpokenWithReason(true, "live_natural_completion")
                if (reconnectWhenIdle) reconnectNow()
            }
        }
    }

    // ── link ──

    private fun dropped(gen: Int) {
        if (gen != generation.get() || closed) return
        setupCompleted = false
        setup.complete(false)
        if (!reconnectingFlag.compareAndSet(false, true)) return
        listener.onReconnecting("gemini_live_drop_${drops + 1}")
        scope.launch {
            try {
                while (!closed && !setupCompleted) {
                    drops++
                    if (drops > MAX_DROPS) {
                        listener.onTrouble("LIVE_LINK_LOST:Lost the connection to Gemini Live.")
                        return@launch
                    }
                    // Discard possibly-expired session resumption handle after 2 consecutive drops.
                    if (drops >= 2) resumeHandle = null
                    if (answering) cutReply(reason = "live_link_dropped")
                    delay((BASE_BACKOFF_MS shl (drops - 1).coerceAtMost(4)).coerceAtMost(MAX_BACKOFF_MS))
                    if (closed) return@launch
                    connect()
                    if (withTimeoutOrNull(SETUP_TIMEOUT_MS) { setup.await() } == true) {
                        return@launch
                    }
                }
            } finally {
                reconnectingFlag.set(false)
            }
        }
    }

    private fun reconnectNow() {
        reconnectWhenIdle = false
        if (!reconnectingFlag.compareAndSet(false, true)) return
        listener.onReconnecting("gemini_live_goaway_refresh")
        scope.launch {
            try {
                if (closed) return@launch
                connect()
                if (withTimeoutOrNull(SETUP_TIMEOUT_MS) { setup.await() } != true && !closed) {
                    resumeHandle = null
                    connect()
                    withTimeoutOrNull(SETUP_TIMEOUT_MS) { setup.await() }
                }
            } finally {
                reconnectingFlag.set(false)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        generation.incrementAndGet()
        listening = false
        micHealthJob?.cancel()
        mic.stop()
        noiseIdleJob?.cancel()
        maxSpeechJob?.cancel()
        settleJob?.cancel()
        sayWatchdog?.cancel()
        if (answering) cutReply(notify = false)
        ws?.close(1000, "bye")
        ws = null
        if (manageCommAudio) CommAudio.leave(context)
    }

    private companion object {
        const val TAG = "LiveVoice"
        const val SETUP_TIMEOUT_MS = 8_000L
        const val SETTLE_MS = 950L
        const val STREAM_END_DELAY_MS = 220L
        const val PRE_ROLL_CHUNKS = 14
        const val NOISE_IDLE_TIMEOUT_MS = 9_000L
        const val MAX_SPEECH_MS = 22_000L
        const val SAY_TIMEOUT_MS = 10_000L
        const val POLL_MS = 15L
        const val STARVE_GIVE_UP_MS = 10_000L
        const val MAX_HARDWARE_DRAIN_MS = 2_500L
        const val TAIL_MS = 240L
        const val MAX_DROPS = 6
        const val BASE_BACKOFF_MS = 400L
        const val MAX_BACKOFF_MS = 6_000L

        /** One client for every session: each OkHttpClient owns thread pools. */
        val client: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(java.time.Duration.ofSeconds(20))
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .build()
    }
}
