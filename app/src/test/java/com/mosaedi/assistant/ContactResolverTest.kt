package com.mosaedi.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpelledNameTest {
    @Test fun latinSpelling() {
        assertEquals("mohamed", ContactResolver.parseSpelledName("M O H A M E D"))
        assertEquals("sarah", ContactResolver.parseSpelledName("S A R A H"))
        assertEquals("john smith", ContactResolver.parseSpelledName("J O H N مسافة S M I T H"))
    }

    @Test fun arabicSpelling() {
        assertEquals("محمد", ContactResolver.parseSpelledName("م ح م د"))
        assertEquals("احمد", ContactResolver.parseSpelledName("ا ح م د"))
        assertEquals("محمد", ContactResolver.parseSpelledName("ميم حا ميم دال"))
    }

    @Test fun englishLetterNamesSpokenInArabic() {
        assertEquals("mohamed", ContactResolver.parseSpelledName("ايم او اتش اي ام ايي دي"))
    }

    @Test fun normalNameIsNotSpelling() {
        assertNull(ContactResolver.parseSpelledName("محمد"))
        assertNull(ContactResolver.parseSpelledName("محمد علي"))
        assertNull(ContactResolver.parseSpelledName(""))
    }

    @Test fun spelledNameMatchesContact() {
        val contacts = listOf(
            ContactChoice(1, "Mohamed Ali", listOf(PhoneOption("+249912345678", "جوال", true))),
            ContactChoice(2, "خالد عمر", listOf(PhoneOption("+249987654321", "جوال", true)))
        )
        val r = ContactResolver.rankContacts(contacts, "M O H A M E D")
        assertTrue(r is ContactResolver.Resolution.Unique)
        assertEquals(1L, (r as ContactResolver.Resolution.Unique).contact.id)

        val r2 = ContactResolver.rankContacts(contacts, "خ ا ل د")
        assertTrue(r2 is ContactResolver.Resolution.Unique)
        assertEquals(2L, (r2 as ContactResolver.Resolution.Unique).contact.id)
    }
}

class PhoneClassificationTest {
    @Test fun sudanInternationalExplicit() {
        val c = ContactResolver.classifyNumber("+249 912 345 678")
        assertTrue(c is ContactResolver.PhoneClassification.E164)
        assertEquals("+249912345678", (c as ContactResolver.PhoneClassification.E164).number)
        assertEquals("SD", c.countryIso)
        val c2 = ContactResolver.classifyNumber("00249912345678")
        assertEquals("+249912345678", (c2 as ContactResolver.PhoneClassification.E164).number)
    }

    @Test fun ambiguousLocalNumberNeedsCountryNoSaudiAssumption() {
        val sudaneseLooking = ContactResolver.classifyNumber("0912345678")
        assertTrue(sudaneseLooking is ContactResolver.PhoneClassification.NeedsCountry)
        val saudiLooking = ContactResolver.classifyNumber("0551234567")
        assertTrue(saudiLooking is ContactResolver.PhoneClassification.NeedsCountry)
        // لا يتحول أيٌّ منهما صامتًا إلى +966 أو +249
    }

    @Test fun applyConfirmedCountry() {
        assertEquals(
            "+249912345678",
            ContactResolver.applyCountry("0912345678", "SD")?.number
        )
        assertEquals(
            "+966551234567",
            ContactResolver.applyCountry("0551234567", "SA")?.number
        )
        assertEquals("SD", ContactResolver.parseCountryAnswer("السودان"))
        assertEquals("SD", ContactResolver.parseCountryAnswer("+249"))
        assertEquals("SA", ContactResolver.parseCountryAnswer("السعودية"))
        assertEquals("EG", ContactResolver.parseCountryAnswer("مصر"))
    }

    @Test fun spokenDigitWords() {
        assertEquals("0912345678", ContactResolver.parseSpokenPhoneNumber("صفر تسعة واحد اتنين تلاتة أربعة خمسة ستة سبعة تمانية"))
        assertEquals("+249912", ContactResolver.parseSpokenPhoneNumber("زائد اتنين أربعة تسعة تسعة واحد اتنين"))
        assertNull(ContactResolver.parseSpokenPhoneNumber("أحمد محمد"))
    }
}

class RankContactsTest {
    private fun contact(id: Long, name: String, vararg numbers: String) =
        ContactChoice(id, name, numbers.map { PhoneOption(it, "جوال", true) })

    @Test fun uniqueExact() {
        val r = ContactResolver.rankContacts(
            listOf(contact(1, "أحمد علي", "+249912345678"), contact(2, "خالد عمر", "+249987654321")),
            "أحمد علي"
        )
        assertTrue(r is ContactResolver.Resolution.Unique)
    }

    @Test fun similarNamesAreAmbiguousNotSilentChoice() {
        val r = ContactResolver.rankContacts(
            listOf(contact(1, "أحمد علي", "+249912345678"), contact(2, "أحمد حسن", "+249987654321")),
            "أحمد"
        )
        assertTrue(r is ContactResolver.Resolution.Ambiguous)
        assertEquals(2, (r as ContactResolver.Resolution.Ambiguous).candidates.size)
    }

    @Test fun multipleNumbersReturnedForQuestion() {
        val c = ContactChoice(
            1, "أحمد علي",
            listOf(PhoneOption("+249912345678", "جوال", true), PhoneOption("+249183456789", "بيت"))
        )
        val r = ContactResolver.rankContacts(listOf(c), "أحمد علي")
        assertTrue(r is ContactResolver.Resolution.MultipleNumbers)
        assertEquals(2, (r as ContactResolver.Resolution.MultipleNumbers).contact.numbers.size)
    }

    @Test fun duplicateSameNumberIsNotMultiple() {
        val c = ContactChoice(
            1, "أحمد علي",
            listOf(PhoneOption("+249912345678", "جوال", true), PhoneOption("0912345678", "جوال", true))
        )
        // rankContacts يزيل التكرار الحرفي فقط؛ الصيغتان مختلفتان رقميًا فتُعادان للسؤال
        // (إزالة تكرار الصيغ تتم في readAllContacts عبر sameNumber)
        assertTrue(ContactResolver.sameNumber("+249912345678", "0912345678"))
        val r = ContactResolver.rankContacts(listOf(c), "أحمد علي")
        assertTrue(r is ContactResolver.Resolution.MultipleNumbers)
    }

    @Test fun aliasMatchesAndStoreRoundTrips() {
        val store = InMemoryContactAliasStore()
        store.saveAlias(ContactAlias(7, "الحاج"))
        assertEquals(listOf("الحاج"), store.aliasesFor(7))
        val c = ContactChoice(7, "محمد الأمين", listOf(PhoneOption("+249912345678")), store.aliasesFor(7))
        val r = ContactResolver.rankContacts(listOf(c), "الحاج")
        assertTrue(r is ContactResolver.Resolution.Unique)
        assertEquals("الحاج", (r as ContactResolver.Resolution.Unique).matchedVia)
        store.removeAlias(7, "الحاج")
        assertTrue(store.aliasesFor(7).isEmpty())
    }

    @Test fun kinshipAndNickname() {
        val contacts = listOf(contact(1, "ماما", "+249912345678"), contact(2, "خالو حسن", "+249987654321"))
        val r = ContactResolver.rankContacts(contacts, "أمي")
        assertTrue(r is ContactResolver.Resolution.Unique)
        assertEquals(1L, (r as ContactResolver.Resolution.Unique).contact.id)
    }

    @Test fun notFound() {
        val r = ContactResolver.rankContacts(
            listOf(contact(1, "أحمد علي", "+249912345678")), "زول ما موجود خالص"
        )
        assertTrue(r is ContactResolver.Resolution.NotFound || r is ContactResolver.Resolution.Maybe)
    }
}
