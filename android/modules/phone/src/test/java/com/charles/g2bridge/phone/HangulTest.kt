package com.charles.g2bridge.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HangulTest {
    private fun strict(name: String, q: String) = Hangul.rank(Hangul.compact(name), Hangul.compact(q), loose = false)
    private fun loose(name: String, q: String) = Hangul.rank(Hangul.compact(name), Hangul.compact(q), loose = true)

    @Test fun initialOfSyllable() {
        assertEquals('ㅎ', Hangul.initial('홍'))
        assertEquals('ㄲ', Hangul.initial('꽃'))
        assertEquals('ㅇ', Hangul.initial('운'))
        assertEquals('a', Hangul.initial('a'))
    }

    @Test fun plainNameMatch() {
        assertEquals(0, strict("홍길동", "홍길동"))
        assertEquals(1, strict("홍길동", "홍길"))
        assertEquals(2, strict("김홍길동", "홍길동"))
        assertNull(strict("홍길동", "고운"))
    }

    @Test fun choseongQuery() {
        assertEquals(0, strict("홍길동", "ㅎㄱㄷ"))
        assertEquals(1, strict("홍길동", "ㅎㄱ"))
        assertEquals(0, strict("홍길동", "홍ㄱㄷ"))    // 섞어 쓴 경우
        assertEquals(2, strict("엄마 홍길동", "ㅎㄱㄷ")) // 공백 무시
        assertNull(strict("홍길동", "ㅎㄷ"))           // 연속이어야 함
    }

    @Test fun looseInitialsOnlyForSyllables() {
        assertNull(strict("고운", "구원"))
        assertEquals(0, loose("고운", "구원"))         // 음성인식 오인식 보정
        assertEquals(0, loose("김영", "구원"))
        assertNull(loose("고운", "고은미"))            // 검색어가 더 길면 불일치
    }

    @Test fun spacesAndCase() {
        assertEquals(0, strict("홍 길동", "홍길동"))
        assertEquals(1, strict("John Smith", "john"))
    }
}
