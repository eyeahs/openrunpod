package com.openrunpod.ui

import com.openrunpod.platform.usesKorean

/** Read the active app locale when rendering. Never use a translated string as a storage key. */
internal fun localized(ko: String, en: String): String = if (usesKorean()) ko else en
