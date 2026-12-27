package com.privatetube.app.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RegionTest {
    @Test fun theSafeForWorkEditionIsRecognisedByTheClassOfTheBody() {
        assertEquals(true, isSafeForWorkPage("<html><body class=\"sfw-page logged-out\"></body></html>"))
        assertEquals(true, isSafeForWorkPage("<body data-x=\"1\" class=\"logged-out sfw-page\">"))
    }

    @Test fun theUsualSiteIsNotTakenForIt() {
        assertEquals(false, isSafeForWorkPage("<body class=\"logged-out\"><div class=\"sfw-page\">sfw-page</div></body>"))
        assertEquals(false, isSafeForWorkPage("<body class=\"not-sfw-page\">"))
        assertEquals(false, isSafeForWorkPage("<body>"))
    }

    @Test fun aPlaylistOrAnotherTextSaysNothing() {
        assertNull(isSafeForWorkPage("#EXTM3U"))
    }
}
