package codes.madera.crossfog.watch.link

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The link identity in the watch's real Keystore, under a test alias. */
class WatchKeystoreIdentityTest {
    private val alias = "crossfog.link.test.watch"

    @After
    fun cleanUp() {
        WatchKeystoreIdentity.delete(alias)
    }

    @Test
    fun anIdentityExistsFromItsFirstLoadUntilItIsDeleted() {
        assertFalse(WatchKeystoreIdentity.exists(alias))
        WatchKeystoreIdentity.loadOrCreate(alias)
        assertTrue(WatchKeystoreIdentity.exists(alias))
        WatchKeystoreIdentity.delete(alias)
        assertFalse(WatchKeystoreIdentity.exists(alias))
    }
}
