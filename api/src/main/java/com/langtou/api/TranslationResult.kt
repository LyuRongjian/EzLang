package com.langtou.api

import android.os.Parcel
import android.os.Parcelable

/**
 * 一条待翻文本的最终处置结果。
 *
 * 关键约定：[status] 决定调用方是否有权把 [text] 写进 guest 内存。
 * 只有 [READY] 和 [FOLDED] 可以注入；[REJECTED] 必须保留原文，
 * 否则游戏字图集会画出方块或整行空白——那比看到日文更糟。
 */
data class TranslationResult(
    val source: String,
    val text: String,
    val status: Int,
    val missing: String = "",
    val origin: String = ORIGIN_MODEL,
    val quality: Int = QUALITY_UNKNOWN,
) : Parcelable {

    val injectable: Boolean get() = status == READY || status == FOLDED

    constructor(src: Parcel) : this(
        source = src.readString() ?: "",
        text = src.readString() ?: "",
        status = src.readInt(),
        missing = src.readString() ?: "",
        origin = src.readString() ?: ORIGIN_MODEL,
        quality = src.readInt(),
    )

    override fun writeToParcel(dst: Parcel, flags: Int) {
        dst.writeString(source)
        dst.writeString(text)
        dst.writeInt(status)
        dst.writeString(missing)
        dst.writeString(origin)
        dst.writeInt(quality)
    }

    override fun describeContents(): Int = 0

    companion object {
        const val READY = 0
        const val FOLDED = 1
        const val REJECTED = 2
        const val PENDING = 3

        const val ORIGIN_MODEL = "model"
        const val ORIGIN_MANUAL = "manual"
        const val ORIGIN_CACHE = "cache"
        const val ORIGIN_GLOSSARY = "glossary"

        const val QUALITY_UNKNOWN = 0
        const val QUALITY_LIKELY_OK = 1
        const val QUALITY_NEEDS_REVIEW = 2

        @JvmField
        val CREATOR: Parcelable.Creator<TranslationResult> = object : Parcelable.Creator<TranslationResult> {
            override fun createFromParcel(src: Parcel): TranslationResult = TranslationResult(src)
            override fun newArray(size: Int): Array<TranslationResult?> = arrayOfNulls(size)
        }
    }
}
