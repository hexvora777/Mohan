package com.aura.aura_ui.zara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZaraTamilCommandEngineTest {

    @Test
    fun `creator identity responds with Mohanraj and Hexvora in Tamil and English`() {
        val ta1 = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("unna yaaru create pannanga", tamil = true)
        assertNotNull(ta1)
        assertTrue(ta1!!.contains("மோகன்ராஜ்"))
        assertTrue(ta1.contains("Hexvora"))

        val ta2 = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("உன்னை யாரு உருவாக்கினா", tamil = true)
        assertNotNull(ta2)
        assertTrue(ta2!!.contains("மோகன்ராஜ்"))

        val en = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("who created you", tamil = false)
        assertNotNull(en)
        assertTrue(en!!.contains("Mohanraj (Hexvora)"))
    }

    @Test
    fun `normal action verbs like call pannanga do not falsely trigger creator reply`() {
        assertNull(ZaraTamilCommandEngine.tryCreatorIdentityQuestion("amma ku call pannanga", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryCreatorIdentityQuestion("whatsapp open pannanga", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryCreatorIdentityQuestion("battery evlo irukku", tamil = true))
    }

    @Test
    fun `morphe hallucination detector flags noise words unless user gave explicit open verb`() {
        assertTrue(ZaraTamilCommandEngine.isMorpheNoiseWords(listOf("morphe")))
        assertTrue(ZaraTamilCommandEngine.isMorpheNoiseWords(listOf("morph")))
        assertFalse(ZaraTamilCommandEngine.isMorpheNoiseWords(listOf("whatsapp")))
        assertFalse(ZaraTamilCommandEngine.hasExplicitOpenVerb("morphe"))
        assertTrue(ZaraTamilCommandEngine.hasExplicitOpenVerb("morphe open pannu"))
        assertTrue(ZaraTamilCommandEngine.hasExplicitOpenVerb("open morphe"))
        assertTrue(ZaraTamilCommandEngine.hasExplicitOpenVerb("morphe திற"))
    }

    @Test
    fun `creator detailed bio includes full Mohanraj Pudukkottai Hexvora777 tribute`() {
        val bio = ZaraTamilCommandEngine.tryCreatorIdentityQuestion("tell me details about mohanraj", tamil = true)
        assertNotNull(bio)
        assertTrue(bio!!.contains("THE CREATOR BEHIND ZARA AI"))
        assertTrue(bio.contains("Pudukkottai, Tamil Nadu, India"))
        assertTrue(bio.contains("@Hexvora777"))
        assertTrue(bio.contains("தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்."))
    }

    @Test
    fun `call target extraction handles Tamil suffixes and phone verbs cleanly`() {
        assertEquals("அம்மா", ZaraTamilCommandEngine.extractCallTargetCandidate("அம்மாவுக்கு கால் பண்ணு"))
        assertEquals("மோகன்", ZaraTamilCommandEngine.extractCallTargetCandidate("மோகனுக்கு போன் பண்ணு"))
        assertEquals("Amma", ZaraTamilCommandEngine.extractCallTargetCandidate("Amma ku call pannu"))
        assertEquals("Mohanraj", ZaraTamilCommandEngine.extractCallTargetCandidate("Mohanraj-ukku phone podu"))
    }

    @Test
    fun `tamil transliteration maps common contact names accurately`() {
        assertEquals("ravi", ZaraTamilCommandEngine.transliterateTamilToLatin("ரவி"))
        assertEquals("mokanraj", ZaraTamilCommandEngine.transliterateTamilToLatin("மோகன்ராஜ்"))
        assertEquals("arun", ZaraTamilCommandEngine.transliterateTamilToLatin("அருண்"))
    }

    @Test
    fun `instant offline time date and greeting handlers match cleanly`() {
        assertNotNull(ZaraTamilCommandEngine.tryTimeDateReply("இப்போ மணி என்ன", tamil = true))
        assertNotNull(ZaraTamilCommandEngine.tryTimeDateReply("today date what day is it", tamil = false))
        assertNull(ZaraTamilCommandEngine.tryTimeDateReply("set 7 am alarm", tamil = true))

        assertNotNull(ZaraTamilCommandEngine.tryGreetingOrThanks("வணக்கம்", "வணக்கம்", tamil = true))
        assertNotNull(ZaraTamilCommandEngine.tryGreetingOrThanks("நன்றி", "நன்றி", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryGreetingOrThanks("open chatgpt", "open chatgpt", tamil = true))
    }

    @Test
    fun `contact matcher never falsely matches Aa for Amma and disambiguates multiple matches`() {
        val withBoth = listOf("Aa" to "+911111111111", "Amma" to "+919876543210")
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Amma", "+919876543210"),
            ZaraTamilCommandEngine.matchContactsFromList("அம்மா", withBoth),
        )

        val onlyShort = listOf("Aa" to "+911111111111", "A" to "+912222222222")
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.NotFound,
            ZaraTamilCommandEngine.matchContactsFromList("அம்மா", onlyShort),
        )

        val multiple = listOf("Amma Home" to "+91111", "Amma Jio" to "+91222", "Aa" to "+91333")
        val amb = ZaraTamilCommandEngine.matchContactsFromList("அம்மா", multiple)
        assertTrue(amb is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous)
        assertEquals(2, (amb as ZaraTamilCommandEngine.ContactLookupResult.Ambiguous).candidates.size)

        val fuzzySingle = ZaraTamilCommandEngine.matchContactsFromList("Mohan", listOf("Mohanraj" to "+91444"))
        assertTrue(fuzzySingle is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous)
    }

    @Test
    fun `wake attention phrase does not restart greeting and strips Hey Zara trailing command`() {
        assertEquals("அம்மாவுக்கு கால் பண்ணு", ZaraTamilCommandEngine.stripLeadingWakePhrase("Hey Zara அம்மாவுக்கு கால் பண்ணு"))
        assertEquals("", ZaraTamilCommandEngine.stripLeadingWakePhrase("hey zara"))
        assertEquals("சொல்லுங்க?", ZaraTamilCommandEngine.tryGreetingOrThanks("zara", "zara", tamil = true, isActiveConversation = true))
        assertEquals("சொல்லுங்க?", ZaraTamilCommandEngine.tryGreetingOrThanks("hey zara", "hey zara", tamil = true, isActiveConversation = true))
        assertEquals(
            "சொல்லுங்க, என்ன செய்ய வேண்டும்?",
            ZaraTamilCommandEngine.tryGreetingOrThanks("வணக்கம்", "வணக்கம்", tamil = true, isActiveConversation = true),
        )
    }

    @Test
    fun `normalizeDialableNumber strips formatting spaces and hyphens while preserving plus`() {
        assertEquals("+919876543210", ZaraTamilCommandEngine.normalizeDialableNumber("+91 98765-43210"))
        assertEquals("04424567890", ZaraTamilCommandEngine.normalizeDialableNumber("(044) 2456-7890"))
    }

    @Test
    fun `exact full contact name beats Hari Amma or Frd Amma without unnecessary listing`() {
        val familyContacts = listOf(
            "Amma" to "+919876543210",
            "Hari Amma" to "+911111111111",
            "Frd Amma" to "+912222222222",
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Amma", "+919876543210"),
            ZaraTamilCommandEngine.matchContactsFromList("Amma", familyContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Hari Amma", "+911111111111"),
            ZaraTamilCommandEngine.matchContactsFromList("Hari Amma", familyContacts),
        )
    }

    @Test
    fun `duplicate identical contact names return Ambiguous and disambiguate with last4 digits`() {
        val dupAmma = listOf(
            "Amma" to "+919876543210",
            "Amma" to "+919443007890",
            "Hari Amma" to "+911111111111",
        )
        val res = ZaraTamilCommandEngine.matchContactsFromList("Amma", dupAmma)
        assertTrue(res is ZaraTamilCommandEngine.ContactLookupResult.Ambiguous)
        val candidates = (res as ZaraTamilCommandEngine.ContactLookupResult.Ambiguous).candidates
        assertEquals(2, candidates.size)
        val labels = ZaraTamilCommandEngine.buildDisambiguatedOptionLabels(candidates)
        assertEquals(listOf("Amma (3210)", "Amma (7890)"), labels)
        assertEquals(candidates[1], ZaraTamilCommandEngine.matchDisambiguatedCandidate("amma (7890)", candidates, labels))
        assertEquals(candidates[0], ZaraTamilCommandEngine.matchDisambiguatedCandidate("முதல்", candidates, labels))
    }

    @Test
    fun `colloquial call fillers and honorifics resolve Monisha sister and Amma ku call panna cleanly`() {
        assertEquals("Amma", ZaraTamilCommandEngine.extractCallTargetCandidate("Amma ku call panna"))
        assertEquals("Amma", ZaraTamilCommandEngine.extractCallTargetCandidate("Amma kku cal panra"))
        assertEquals(
            listOf("Monisha sister", "Monisha"),
            ZaraTamilCommandEngine.extractCallTargetVariants("Monisha sister ku call pannu"),
        )
        val phonebook = listOf(
            "Monisha" to "+919999900001",
            "Sister Mary" to "+918888800002",
        )
        val variants = ZaraTamilCommandEngine.extractCallTargetVariants("Monisha sister ku call pannu")
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Monisha", "+919999900001"),
            ZaraTamilCommandEngine.matchContactsFromVariants(variants, phonebook),
        )
        val verbatimPhonebook = listOf("Monisha Sister" to "+917777700003") + phonebook
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Monisha Sister", "+917777700003"),
            ZaraTamilCommandEngine.matchContactsFromVariants(variants, verbatimPhonebook),
        )
    }

    @Test
    fun `voice standby command enters standby without misfiring on app or call queries`() {
        val taStandby = ZaraTamilCommandEngine.tryStandbyCommand("standby mode ku po", "standby mode ku po", tamil = true)
        assertNotNull(taStandby)
        assertTrue(taStandby!!.didEnterStandby)

        val enStandby = ZaraTamilCommandEngine.tryStandbyCommand("go to standby", "go to standby", tamil = false)
        assertNotNull(enStandby)
        assertTrue(enStandby!!.didEnterStandby)

        val taPothum = ZaraTamilCommandEngine.tryStandbyCommand("போதும் ஜாரா", "போதும் ஜாரா", tamil = true)
        assertNotNull(taPothum)
        assertTrue(taPothum!!.didEnterStandby)

        assertNull(ZaraTamilCommandEngine.tryStandbyCommand("Amma ku call pannu", "amma ku call pannu", tamil = true))
        assertNull(ZaraTamilCommandEngine.tryStandbyCommand("torch off pannu", "torch off pannu", tamil = true))
    }

    @Test
    fun `extractYouTubeQuery strips conversational framing words cleanly`() {
        assertEquals("Leo", ZaraTamilCommandEngine.extractYouTubeQuery("YouTube open panni Leo song play pannu"))
        assertNull(ZaraTamilCommandEngine.extractYouTubeQuery("YouTube open panni intha song play pannu"))
        assertEquals("Anirudh", ZaraTamilCommandEngine.extractYouTubeQuery("யூடியூப்ல Anirudh பாட்டு போடு"))
    }

    @Test
    fun `extractPhoneNumberFromUtterance parses spoken words and digit groups`() {
        assertEquals(
            "9876543210",
            ZaraTamilCommandEngine.extractPhoneNumberFromUtterance("nine eight seven six five four three two one zero ku call pannu"),
        )
        assertEquals(
            "9876543210",
            ZaraTamilCommandEngine.extractPhoneNumberFromUtterance("Naan solra 98765 43210 intha number ku call pannu"),
        )
    }

    @Test
    fun `matchContactsFromList matches Indian Tamil STT names to English saved contacts`() {
        val indianContacts = listOf(
            "Priya" to "+919000000001",
            "Karthik" to "+919000000002",
            "Dinesh" to "+919000000003",
            "Bala" to "+919000000004",
            "Sundar" to "+919000000005",
            "Praveen" to "+919000000006",
            "Mohan" to "+919000000007",
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Priya", "+919000000001"),
            ZaraTamilCommandEngine.matchContactsFromList("பிரியா", indianContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Karthik", "+919000000002"),
            ZaraTamilCommandEngine.matchContactsFromList("கார்த்திக்", indianContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Dinesh", "+919000000003"),
            ZaraTamilCommandEngine.matchContactsFromList("தினேஷ்", indianContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Bala", "+919000000004"),
            ZaraTamilCommandEngine.matchContactsFromList("பாலா", indianContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Sundar", "+919000000005"),
            ZaraTamilCommandEngine.matchContactsFromList("சுந்தர்", indianContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Praveen", "+919000000006"),
            ZaraTamilCommandEngine.matchContactsFromList("பிரவீன்", indianContacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Mohan", "+919000000007"),
            ZaraTamilCommandEngine.matchContactsFromList("மோகன்", indianContacts),
        )
    }

    @Test
    fun `long call sentences rescue embedded contacts and ignore placeholder words`() {
        assertEquals(emptyList<String>(), ZaraTamilCommandEngine.extractCallTargetVariants("intha number ku call pannu"))

        val contacts = listOf(
            "Amma" to "+919876543210",
            "Hari Amma" to "+911111111111",
            "Karthik" to "+919000000002",
        )
        val longTanglish = "Naan oru particular name solli Hari Amma kitta ippo call pannu"
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Hari Amma", "+911111111111"),
            ZaraTamilCommandEngine.findMentionedContactsInUtterance(longTanglish, contacts),
        )
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Hari Amma", "+911111111111"),
            ZaraTamilCommandEngine.matchContactsFromVariantsAndSentence(
                longTanglish,
                ZaraTamilCommandEngine.extractCallTargetVariants(longTanglish),
                contacts,
            ),
        )

        val longTamil = "நான் சொல்ற கார்த்திக் நம்பருக்கு உடனே கால் பண்ணு"
        assertEquals(
            ZaraTamilCommandEngine.ContactLookupResult.ExactUnique("Karthik", "+919000000002"),
            ZaraTamilCommandEngine.matchContactsFromVariantsAndSentence(
                longTamil,
                ZaraTamilCommandEngine.extractCallTargetVariants(longTamil),
                contacts,
            ),
        )
    }

    @Test
    fun `phase1 - wake strip leaves Sara intact and time query excludes calendar meetings`() {
        assertEquals("Sara-ku call pannu", ZaraTamilCommandEngine.stripLeadingWakePhrase("Sara-ku call pannu"))
        assertEquals("Play Zara Zara", ZaraTamilCommandEngine.stripLeadingWakePhrase("Play Zara Zara"))
        assertNull(ZaraTamilCommandEngine.tryTimeDateReply("what time is my meeting tomorrow", tamil = false))
    }

    @Test
    fun `phase1 - disambiguated candidate matches ordinals and cleaned wake tokens`() {
        val cands = listOf("Amma" to "+919876543210", "Amma" to "+919443007890")
        val labels = listOf("Amma (3210)", "Amma (7890)")
        assertEquals(cands[1], ZaraTamilCommandEngine.matchDisambiguatedCandidate("zara second one please", cands, labels))
        assertEquals(cands[0], ZaraTamilCommandEngine.matchDisambiguatedCandidate("1", cands, labels))
    }
}
