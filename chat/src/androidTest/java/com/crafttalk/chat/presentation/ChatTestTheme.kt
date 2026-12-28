package com.crafttalk.chat.presentation

import android.content.Context
import com.crafttalk.chat.R
import com.crafttalk.chat.test.R as TestR
import com.crafttalk.chat.utils.ChatAttr

internal fun Context.initializeChatTheme() {
    val attributes = obtainStyledAttributes(TestR.style.OutgoingMessagesTestTheme, R.styleable.ChatView)
    try {
        ChatAttr.getInstance(attributes, this)
    } finally {
        attributes.recycle()
    }
}
