package com.aswin.musictransfer

import org.junit.Assert.*
import org.junit.Test

class MatchTest {
    private fun yt(title: String, artists: String, s: Int = 200) = Track("x", title, artists, "", s)
    private fun sp(title: String, vararg artists: String, s: Int = 200) = Candidate(title, title, artists.toList(), s)
    private fun same(t: Track, c: Candidate) = Match.best(t, listOf(c)) != null

    @Test fun accepts() {
        assertTrue(same(yt("Somewhere Only We Know", "Keane"), sp("Somewhere Only We Know", "Keane", s = 202)))
        assertTrue(same(yt("Halo (Official Video)", "Beyonce"), sp("Halo", "Beyoncé")))
        assertTrue(same(yt("Pat Benatar - We Belong (Official Music Video)", "SomeChannel"), sp("We Belong", "Pat Benatar", s = 208)))
        assertTrue(same(yt("Dai Dai (feat. Burna Boy)", "Shakira & Burna Boy"), sp("Dai Dai", "Shakira", "Burna Boy")))
        assertTrue(same(yt("Africa", "TOTO"), sp("Africa - 2018 Remaster", "TOTO")))
        assertTrue(same(yt("तुम ही हो", "Arijit Singh"), sp("तुम ही हो", "Arijit Singh")))
        assertTrue(same(yt("Don’t Stop Me Now", "Queen"), sp("Don't Stop Me Now - Remastered 2011", "Queen")))
    }

    @Test fun rejects() {
        assertFalse(same(yt("Creep", "Radiohead"), sp("Creep (Acoustic)", "Radiohead")))
        assertFalse(same(yt("Creep", "Radiohead"), sp("Creep - Live", "Radiohead")))
        assertFalse(same(yt("Creep (Live)", "Radiohead"), sp("Creep", "Radiohead")))
        assertFalse(same(yt("Halo", "Beyoncé"), sp("Halo", "Piano Tribute Players")))
        assertFalse(same(yt("Halo", "Beyoncé"), sp("Halo", "Beyoncé", s = 260)))
        assertFalse(same(yt("Another Brick In The Wall Part 1", "Pink Floyd"), sp("Another Brick In The Wall Part 2", "Pink Floyd")))
        assertFalse(same(yt("One Last Time", "Ariana Grande"), sp("Break Free", "Ariana Grande")))
    }

    @Test fun picksClosestLength() {
        val got = Match.best(yt("Halo", "Beyoncé"), listOf(Candidate("far", "Halo", listOf("Beyoncé"), 210), Candidate("near", "Halo", listOf("Beyoncé"), 201)))
        assertEquals("near", got!!.uri)
    }
}
