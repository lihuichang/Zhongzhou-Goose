/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.utils

import android.app.Dialog
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog

/** Call after content installation for forms that can create text fields dynamically. */
internal fun Dialog.allowImeInput() {
    window?.apply {
        clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        enableImeResize()
    }
}

/**
 * `SOFT_INPUT_ADJUST_RESIZE` 自 API 30 起标记弃用，但动态插入输入框的对话框仍需
 * 该行为来让 IME 与内容一起调整布局。
 */
@Suppress("DEPRECATION")
internal fun Window.enableImeResize() {
    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
}

/**
 * Change positive button listener **AFTER** [AlertDialog.show] has been called.
 *
 * In the listener: `true` to dismiss the dialog; `false` to keep the dialog open.
 */
fun AlertDialog.onPositiveButtonClick(
    listener: AlertDialog.() -> Boolean?
): AlertDialog {
    getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
        if (listener.invoke(this) == true) dismiss()
    }
    return this
}
