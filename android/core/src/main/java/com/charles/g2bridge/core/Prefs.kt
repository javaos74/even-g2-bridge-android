package com.charles.g2bridge.core

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

/** 브릿지 공통 설정: 토큰, 모듈 켜짐 여부. 모듈별 설정은 module(id) 파일에 따로 둔다 */
object Prefs {
    private const val FILE = "bridge"
    private const val KEY_TOKEN = "token"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // 헷갈리는 글자(0/O, 1/I) 제외

    private fun sp(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun token(context: Context): String = sp(context).getString(KEY_TOKEN, null) ?: newToken(context)

    fun newToken(context: Context): String {
        val rnd = SecureRandom()
        val t = (1..12).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("")
        sp(context).edit().putString(KEY_TOKEN, t).apply()
        return t
    }

    fun isEnabled(context: Context, moduleId: String): Boolean =
        sp(context).getBoolean("module.$moduleId.enabled", false)

    fun setEnabled(context: Context, moduleId: String, on: Boolean) {
        sp(context).edit().putBoolean("module.$moduleId.enabled", on).apply()
    }

    fun module(context: Context, moduleId: String): SharedPreferences =
        context.getSharedPreferences("module.$moduleId", Context.MODE_PRIVATE)
}
