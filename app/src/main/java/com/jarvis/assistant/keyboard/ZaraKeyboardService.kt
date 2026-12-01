package com.jarvis.assistant.keyboard

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * ZARA AI — Intelligent Custom Keyboard & Input Method Service
 * Inspired by AURA Assistant architecture.
 *
 * Provides high-speed, direct Unicode injection into any active input field across Android
 * (WhatsApp, Chrome, Telegram, ChatGPT, Notes, etc.) supporting both Tamil and English text.
 */
class ZaraKeyboardService : InputMethodService() {

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        Log.i(TAG, "ZaraKeyboardService created")
    }

    override fun onCreateInputView(): View {
        activeInstance = this
        val context = this
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1E182A.toInt())
            setPadding(16, 12, 16, 16)
        }

        val header = TextView(context).apply {
            text = "⚡ ZARA AI Intelligent Keyboard"
            setTextColor(0xFFD4B3FF.toInt())
            textSize = 13f
            setPadding(8, 4, 8, 8)
        }
        root.addView(header)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        fun createBtn(title: String, onClick: () -> Unit): Button {
            return Button(context).apply {
                text = title
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0xFF2E2442.toInt())
                textSize = 12f
                val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(6, 4, 6, 4)
                }
                layoutParams = params
                setOnClickListener { onClick() }
            }
        }

        row.addView(createBtn("Clear") { clearFocusedText() })
        row.addView(createBtn("⌫ Delete") { deleteCharsBackwards(1) })
        row.addView(createBtn("↵ Enter") { sendEnterKey() })
        row.addView(createBtn("Done") { requestHideSelf(0) })

        root.addView(row)
        return root
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        activeInstance = this
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        activeInstance = this
    }

    override fun onDestroy() {
        if (activeInstance == this) {
            activeInstance = null
        }
        super.onDestroy()
        Log.i(TAG, "ZaraKeyboardService destroyed")
    }

    companion object {
        private const val TAG = "ZaraKeyboardService"

        @Volatile
        var activeInstance: ZaraKeyboardService? = null
            private set

        fun isAvailable(): Boolean = activeInstance != null

        fun getCurrentConnection(): InputConnection? = activeInstance?.currentInputConnection

        /**
         * Types Unicode text directly into the active input connection.
         * Supports full Tamil script, emoji, and English without keyboard switching.
         */
        fun typeText(text: String, append: Boolean = true): Boolean {
            val ic = getCurrentConnection()
            if (ic == null) {
                Log.w(TAG, "typeText failed: No active InputConnection available")
                return false
            }

            return try {
                if (!append) {
                    // Select all existing text and overwrite
                    ic.performContextMenuAction(android.R.id.selectAll)
                }
                ic.commitText(text, 1)
                Log.i(TAG, "Successfully injected ${text.length} chars into focused view via IME")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error injecting text via IME: ${e.message}")
                false
            }
        }

        fun clearFocusedText(): Boolean {
            val ic = getCurrentConnection() ?: return false
            return try {
                ic.performContextMenuAction(android.R.id.selectAll)
                ic.commitText("", 1)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error clearing text via IME: ${e.message}")
                false
            }
        }

        fun deleteCharsBackwards(chars: Int = 1): Boolean {
            val ic = getCurrentConnection() ?: return false
            return try {
                ic.deleteSurroundingText(chars, 0)
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting text backwards: ${e.message}")
                false
            }
        }

        fun sendEnterKey(): Boolean {
            val ic = getCurrentConnection() ?: return false
            return try {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error sending Enter key via IME: ${e.message}")
                false
            }
        }
    }
}
