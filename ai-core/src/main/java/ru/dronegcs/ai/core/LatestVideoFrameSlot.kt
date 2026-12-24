package ru.dronegcs.ai.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-entry, latest-frame handoff for a display consumer.
 *
 * offer() never waits for a renderer or GPU. A newer frame replaces and closes
 * the pending lease immediately, bounding retained source frames to one.
 * takeLatest() transfers lease ownership to the caller; the caller must close it
 * after its last CPU/native read or after an explicit GPU completion handoff.
 *
 * This class deliberately owns no thread, timer, executor or GPU synchronization.
 */
class LatestVideoFrameSlot : AutoCloseable {
    private val lock = Any()
    private var pending: VideoFrame? = null
    private var closed = false
    private val closeOnce = AtomicBoolean(false)

    val offeredFrames = AtomicLong(0L)
    val replacedFrames = AtomicLong(0L)
    val takenFrames = AtomicLong(0L)
    val rejectedFrames = AtomicLong(0L)

    /** Takes ownership of [frame], even when the slot is already closed. */
    fun offer(frame: VideoFrame): Boolean {
        val replaced: VideoFrame?
        val accepted = synchronized(lock) {
            if (closed) {
                rejectedFrames.incrementAndGet()
                replaced = null
                false
            } else {
                replaced = pending
                pending = frame
                offeredFrames.incrementAndGet()
                if (replaced != null) replacedFrames.incrementAndGet()
                true
            }
        }
        if (!accepted) frame.close() else replaced?.close()
        return accepted
    }

    /** Transfers the current pending lease to the caller, or returns null. */
    fun takeLatest(): VideoFrame? = synchronized(lock) {
        if (closed) return@synchronized null
        pending.also {
            if (it != null) takenFrames.incrementAndGet()
            pending = null
        }
    }

    override fun close() {
        if (!closeOnce.compareAndSet(false, true)) return
        val abandoned = synchronized(lock) {
            closed = true
            pending.also { pending = null }
        }
        abandoned?.close()
    }
}
