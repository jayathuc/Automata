package com.jayathu.automata.engine

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

data class OcrTextBlock(
    val text: String,
    val bounds: Rect?
)

data class OcrResult(
    val fullText: String,
    val blocks: List<OcrTextBlock>
)

object ScreenReader {

    private const val TAG = "ScreenReader"

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    // The system rejects a takeScreenshot request made within ~333 ms of the
    // previous one (ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT). ML Kit often
    // finishes faster than that, so any loop that captures back-to-back (e.g.
    // ActionExecutor.tapTextWhenReady) got a failure on every other call.
    // Captures are therefore paced and serialized here, once, for all callers.
    private const val MIN_CAPTURE_INTERVAL_MS = 350L
    private const val ERROR_INTERVAL_TIME_SHORT = 3 // AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
    private val captureMutex = Mutex()
    private var lastCaptureRequestAt = 0L // SystemClock.uptimeMillis(), guarded by captureMutex

    /**
     * Takes a screenshot using AccessibilityService.takeScreenshot() (API 30+)
     * and returns the bitmap. Waits out the system's minimum capture interval
     * instead of failing, and retries once if the system still reports the
     * interval as too short.
     */
    suspend fun takeScreenshot(service: AccessibilityService): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.e(TAG, "takeScreenshot requires API 30+, current: ${Build.VERSION.SDK_INT}")
            return null
        }

        return captureMutex.withLock {
            var result: Bitmap? = null
            for (attempt in 1..2) {
                val wait = lastCaptureRequestAt + MIN_CAPTURE_INTERVAL_MS - SystemClock.uptimeMillis()
                if (wait > 0) delay(wait)
                lastCaptureRequestAt = SystemClock.uptimeMillis()
                val capture = captureOnce(service)
                result = capture.bitmap
                if (result != null || capture.errorCode != ERROR_INTERVAL_TIME_SHORT) break
            }
            result
        }
    }

    private class Capture(val bitmap: Bitmap?, val errorCode: Int?)

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureOnce(service: AccessibilityService): Capture {
        return suspendCancellableCoroutine { continuation ->
            service.takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val hardwareBuffer = result.hardwareBuffer
                        val colorSpace = result.colorSpace
                        val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                        hardwareBuffer.close()

                        if (bitmap != null) {
                            // Convert to software bitmap for ML Kit processing
                            val softBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                            bitmap.recycle()
                            if (continuation.isActive) continuation.resume(Capture(softBitmap, null))
                            else softBitmap.recycle()
                        } else {
                            Log.e(TAG, "Failed to create bitmap from screenshot")
                            if (continuation.isActive) continuation.resume(Capture(null, null))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "Screenshot failed with error code: $errorCode")
                        if (continuation.isActive) continuation.resume(Capture(null, errorCode))
                    }
                }
            )
        }
    }

    /**
     * Run OCR on a bitmap and return all recognized text with bounds.
     */
    suspend fun recognizeText(bitmap: Bitmap): OcrResult? {
        val image = InputImage.fromBitmap(bitmap, 0)

        return suspendCancellableCoroutine { continuation ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    val blocks = visionText.textBlocks.flatMap { block ->
                        block.lines.map { line ->
                            OcrTextBlock(
                                text = line.text,
                                bounds = line.boundingBox
                            )
                        }
                    }
                    SecureLog.verbose(TAG, "OCR found ${blocks.size} text lines: ${visionText.text.take(200)}")
                    if (continuation.isActive) {
                        continuation.resume(OcrResult(visionText.text, blocks))
                    }
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "OCR failed", e)
                    if (continuation.isActive) continuation.resume(null)
                }
        }
    }

    /**
     * Take screenshot + run OCR in one call. Convenience method.
     */
    suspend fun captureAndRead(service: AccessibilityService): OcrResult? {
        val bitmap = takeScreenshot(service) ?: return null
        return try {
            recognizeText(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Take screenshot + run OCR, but only on a cropped region of the screen.
     * Useful for reading prices from a specific area (e.g., bottom panel).
     */
    suspend fun captureAndReadRegion(
        service: AccessibilityService,
        region: Rect
    ): OcrResult? {
        val fullBitmap = takeScreenshot(service) ?: return null
        return try {
            // Clamp region to bitmap bounds
            val left = region.left.coerceIn(0, fullBitmap.width)
            val top = region.top.coerceIn(0, fullBitmap.height)
            val right = region.right.coerceIn(left, fullBitmap.width)
            val bottom = region.bottom.coerceIn(top, fullBitmap.height)

            if (right - left <= 0 || bottom - top <= 0) {
                Log.e(TAG, "Invalid crop region after clamping: [$left,$top-$right,$bottom]")
                return null
            }

            val cropped = Bitmap.createBitmap(fullBitmap, left, top, right - left, bottom - top)
            try {
                recognizeText(cropped)
            } finally {
                cropped.recycle()
            }
        } finally {
            fullBitmap.recycle()
        }
    }

    /**
     * Search OCR results for a price matching a pattern like "Rs 150" or "LKR 1,500.00"
     */
    fun extractPrice(ocrResult: OcrResult, prefix: Regex = Regex("""(?:Rs\.?|LKR)\s*""")): String? {
        val pricePattern = Regex("""(?:Rs\.?|LKR)\s*(\d[\d,.]*)""", RegexOption.IGNORE_CASE)

        for (block in ocrResult.blocks) {
            val match = pricePattern.find(block.text)
            if (match != null) {
                val price = sanitizePrice(match.groupValues[1])
                SecureLog.i(TAG, "Price found: $price from raw '${match.groupValues[1]}' in text '${block.text}'")
                return price
            }
        }

        // Also try the full text in case line splitting broke the pattern
        val fullMatch = pricePattern.find(ocrResult.fullText)
        if (fullMatch != null) {
            val price = sanitizePrice(fullMatch.groupValues[1])
            SecureLog.i(TAG, "Price found in full text: $price from raw '${fullMatch.groupValues[1]}'")
            return price
        }

        SecureLog.w(TAG, "No price found in OCR text: ${ocrResult.fullText.take(300)}")
        return null
    }

    /**
     * Sanitize an OCR-read price string.
     *
     * OCR commonly misreads commas as periods, producing strings like "7.733.67"
     * instead of "7,733.67". This function detects and fixes such errors:
     *
     * - Multiple dots: treat all but the last as thousands separators (remove them)
     *   e.g. "7.733.67" → "7733.67", "1.200.50" → "1200.50"
     * - Mixed commas and dots: remove commas (thousands separators), keep last dot
     *   e.g. "7,733.67" → "7733.67"
     * - Only commas: remove them (e.g. "7,733" → "7733")
     * - Single dot: leave as-is (e.g. "733.67" → "733.67")
     *
     * Sri Lankan ride prices are typically 100–99,999 LKR.
     */
    fun sanitizePrice(raw: String): String {
        // Strip any spaces
        var s = raw.trim()

        // Remove commas — they're always thousands separators in LKR
        s = s.replace(",", "")

        // Count remaining dots
        val dotCount = s.count { it == '.' }

        if (dotCount <= 1) {
            // Normal case: "7733.67" or "7733"
            return s
        }

        // Multiple dots: OCR likely misread commas as dots.
        // Keep only the LAST dot as the decimal separator, remove the rest.
        val lastDotIndex = s.lastIndexOf('.')
        val beforeLastDot = s.substring(0, lastDotIndex).replace(".", "")
        val afterLastDot = s.substring(lastDotIndex) // includes the dot
        val fixed = beforeLastDot + afterLastDot
        SecureLog.i(TAG, "sanitizePrice: '$raw' → '$fixed' (fixed ${dotCount - 1} misread comma(s))")
        return fixed
    }

    /**
     * Find text blocks that contain a given substring (case-insensitive).
     */
    fun findTextBlocks(ocrResult: OcrResult, query: String): List<OcrTextBlock> {
        return ocrResult.blocks.filter {
            it.text.contains(query, ignoreCase = true)
        }
    }

    // Fractions of screen height used when the keyboard top can't be read.
    // 0.30 reproduces the old hardcoded 700px lower bound on a 2340px device,
    // and 0.64 reproduces the old 1500px upper bound. Expressing them as
    // fractions makes them scale to any resolution instead of only the one
    // they were originally tuned on.
    private const val RESULTS_TOP_FRACTION = 0.30f
    private const val RESULTS_BOTTOM_FRACTION = 0.64f

    /**
     * The vertical band where address search suggestions appear: below the
     * input fields and above the keyboard.
     *
     * Both edges are anchored to real UI when possible so the band scales to
     * any screen: the top is the bottom of the lowest input field ([minTop]),
     * the bottom is the keyboard's top edge. Fixed fractions of screen height
     * are only a fallback, because input-field chrome has a roughly constant
     * density-scaled height, so a fraction tuned on a tall phone lands too low
     * on a short one and clips the first result (the ZTE destination bug).
     */
    fun searchResultsBand(service: AccessibilityService, minTop: Int? = null): IntRange {
        val (_, screenHeight) = ActionExecutor.getScreenSize(service)
        val top = minTop?.takeIf { it > 0 } ?: (screenHeight * RESULTS_TOP_FRACTION).toInt()
        val keyboardTop = (service as? com.jayathu.automata.service.AutomataAccessibilityService)
            ?.getKeyboardTop()
        val bottom = keyboardTop?.takeIf { it > top }
            ?: (screenHeight * RESULTS_BOTTOM_FRACTION).toInt()
        return top..bottom
    }

    /**
     * Bottom Y of the lowest editable field on screen, or null if none are
     * exposed. Used as the top of the search-results band so suggestions are
     * matched relative to the fields rather than a fixed pixel offset.
     */
    fun inputFieldsBottom(root: android.view.accessibility.AccessibilityNodeInfo?): Int? {
        root ?: return null
        return NodeFinder.findAllNodesRecursive(root) { it.isEditable }
            .mapNotNull { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.height() > 0) r.bottom else null
            }
            .maxOrNull()
    }

    // The three QWERTY rows joined, for detecting when OCR has read a keyboard
    // row as a "result" (e.g. "QWERTYUIOP"). A candidate whose letters are a
    // run of this string is a keyboard row, not an address.
    private const val KEYBOARD_ROWS = "QWERTYUIOPASDFGHJKLZXCVBNM"

    /** True if the block text looks like a row of keyboard keys. */
    fun isLikelyKeyboardRow(text: String): Boolean {
        val letters = text.uppercase().filter { it.isLetter() }
        // Short strings can coincidentally be substrings; require a real run.
        return letters.length >= 4 && KEYBOARD_ROWS.contains(letters)
    }

    /**
     * Address-suggestion candidates from an OCR pass: blocks inside the
     * results band, long enough to be an address, not a known UI label, and
     * not a keyboard row. Sorted top to bottom (PickMe ranks the best match
     * first). Centralizes filtering that was duplicated with a hardcoded pixel
     * band across the PickMe flow.
     */
    fun searchResultCandidates(
        service: AccessibilityService,
        ocr: OcrResult,
        skipTexts: Set<String>,
        minTop: Int? = null
    ): List<OcrTextBlock> {
        val band = searchResultsBand(service, minTop)

        // Y-ranges of blocks that ARE a skip label. OCR often splits a
        // multi-word label ("Saved addresses", "Set location on map") into
        // separate blocks, leaving the trailing word ("addresses", "on map")
        // as a tappable candidate that no skip word matches. Excluding every
        // block whose center sits on a skip label's row removes those
        // leftovers, so those rows are never selected as a result.
        val skipRows = ocr.blocks.mapNotNull { b ->
            val r = b.bounds ?: return@mapNotNull null
            if (skipTexts.any { b.text.contains(it, ignoreCase = true) }) r else null
        }

        return ocr.blocks
            .filter { block ->
                val b = block.bounds ?: return@filter false
                b.top in band &&
                    block.text.length > 3 &&
                    !isLikelyKeyboardRow(block.text) &&
                    skipTexts.none { block.text.contains(it, ignoreCase = true) } &&
                    skipRows.none { row -> b.centerY() in row.top..row.bottom }
            }
            .sortedBy { it.bounds?.top ?: Int.MAX_VALUE }
    }

    /** True if any address suggestion is currently visible. */
    fun hasSearchSuggestions(
        service: AccessibilityService,
        ocr: OcrResult,
        skipTexts: Set<String>,
        minTop: Int? = null
    ): Boolean = searchResultCandidates(service, ocr, skipTexts, minTop).isNotEmpty()
}
