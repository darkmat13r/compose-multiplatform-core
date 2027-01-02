/*
 * Copyright 2027 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package androidx.compose.ui.window

import kotlinx.cinterop.ExperimentalForeignApi
import org.jetbrains.skia.DirectContext
import platform.Foundation.NSBundle
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationDidReceiveMemoryWarningNotification
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSEC_PER_SEC
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_t
import platform.darwin.dispatch_time

/**
 * Keeps the GPU memory Skia caches for one Metal redrawer bounded.
 *
 * Skia keeps every scratch texture and buffer it has drawn with in its resource cache until the cache reaches its
 * budget, which is 256 MiB by default, and Compose never changed it on iOS. An app that draws a lot of short-lived
 * content (clip masks, layers, images) holds that budget for as long as the view is in the window. This manager:
 *
 * - sets a smaller budget when the context is created: the `CMPGpuResourceCacheLimitMB` Info.plist value if the app
 *   sets one, otherwise 1/64 of the device's RAM, kept between [MIN_LIMIT_BYTES] and [MAX_LIMIT_BYTES];
 * - purges everything Skia isn't using when the app receives a memory warning or goes to the background;
 * - trims the cache to a quarter of the budget once the view hasn't drawn for [IDLE_TRIM_SECONDS], keeping the
 *   resources the last frames used.
 *
 * A purge is a resource-limit change (to the target, then back), which makes Skia free unlocked resources
 * least-recently-used first. Every use of [context] by the redrawer must go through [withContext], so that a purge
 * never runs while a frame is being encoded.
 */
@OptIn(ExperimentalForeignApi::class)
internal class GpuResourceCacheManager(
    private val context: DirectContext,
    private val renderingQueue: dispatch_queue_t,
) {
    // Recursive: a frame holds the lock across UIKit callbacks (present, the legacy
    // redrawer's transaction), and one of them may deactivate, drain or dispose this
    // same redrawer on the same thread. A plain lock would deadlock there. A purge or
    // trim that gets the lock while a block is running on this thread (a nested run loop)
    // is put off until the block has finished: it never runs inside a frame.
    private val lock = NSRecursiveLock()
    private val limit: Long = configuredLimitBytes()

    // Guarded by [lock].
    private var isDisposed = false
    private var framesDrawn = 0L
    private var isIdleTrimScheduled = false
    private var blockDepth = 0

    private val observers: List<Any>

    init {
        context.resourceCacheLimit = limit
        val center = NSNotificationCenter.defaultCenter
        observers = listOf(
            UIApplicationDidReceiveMemoryWarningNotification,
            UIApplicationDidEnterBackgroundNotification,
        ).map { name ->
            center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
                dispatch_async(renderingQueue) { purgeTo(0L) }
            }
        }
    }

    /**
     * Runs [block], which may use [context], so that no purge runs at the same time. With [isFrame], the block drew a
     * frame: it arms the idle trim.
     */
    fun <T> withContext(isFrame: Boolean = true, block: () -> T): T {
        lock.lock()
        blockDepth++
        try {
            if (isFrame) framesDrawn++
            return block()
        } finally {
            blockDepth--
            val shouldSchedule = isFrame && !isDisposed && !isIdleTrimScheduled
            if (shouldSchedule) isIdleTrimScheduled = true
            val frames = framesDrawn
            lock.unlock()
            if (shouldSchedule) scheduleIdleTrim(frames)
        }
    }

    /** Stops every later purge. Call it before closing [context]. */
    fun dispose() {
        lock.lock()
        try {
            isDisposed = true
        } finally {
            lock.unlock()
        }
        val center = NSNotificationCenter.defaultCenter
        observers.forEach { center.removeObserver(it) }
    }

    private fun scheduleIdleTrim(framesAtSchedule: Long) {
        val delay = dispatch_time(DISPATCH_TIME_NOW, (IDLE_TRIM_SECONDS * NSEC_PER_SEC.toDouble()).toLong())
        dispatch_after(delay, renderingQueue) {
            lock.lock()
            val reschedule: Long?
            try {
                if (isDisposed) return@dispatch_after
                if (blockDepth == 0 && framesDrawn == framesAtSchedule) {
                    isIdleTrimScheduled = false
                    trimLocked(limit / IDLE_TRIM_DIVISOR)
                    reschedule = null
                } else {
                    reschedule = framesDrawn
                }
            } finally {
                lock.unlock()
            }
            reschedule?.let { scheduleIdleTrim(it) }
        }
    }

    private fun purgeTo(targetBytes: Long) {
        lock.lock()
        val shouldRetry: Boolean
        try {
            // With the recursive lock held, a running block can only be on this thread.
            shouldRetry = !isDisposed && blockDepth > 0
            if (!isDisposed && blockDepth == 0) trimLocked(targetBytes)
        } finally {
            lock.unlock()
        }
        // Reached from a nested run loop inside a frame: try again once the frame is done.
        if (shouldRetry) dispatch_async(renderingQueue) { purgeTo(targetBytes) }
    }

    private fun trimLocked(targetBytes: Long) {
        context.resourceCacheLimit = targetBytes
        context.resourceCacheLimit = limit
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val MIN_LIMIT_BYTES = 32L * MIB
        const val MAX_LIMIT_BYTES = 96L * MIB
        const val RAM_DIVISOR = 64L
        const val IDLE_TRIM_SECONDS = 3.0
        const val IDLE_TRIM_DIVISOR = 4L
        const val INFO_PLIST_KEY = "CMPGpuResourceCacheLimitMB"

        fun configuredLimitBytes(): Long {
            val fromPlist = (NSBundle.mainBundle.objectForInfoDictionaryKey(INFO_PLIST_KEY) as? NSNumber)?.longLongValue
            if (fromPlist != null && fromPlist > 0) return fromPlist * MIB
            val ram = NSProcessInfo.processInfo.physicalMemory.toLong()
            return (ram / RAM_DIVISOR).coerceIn(MIN_LIMIT_BYTES, MAX_LIMIT_BYTES)
        }
    }
}
