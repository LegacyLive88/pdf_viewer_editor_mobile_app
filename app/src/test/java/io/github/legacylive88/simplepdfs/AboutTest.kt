package io.github.legacylive88.simplepdfs

import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Looper
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog

/**
 * "About": the text, its last line with the link to Legacy Live Web, and what a tap on that
 * link does – with an app for web pages on the device and without one.
 */
@RunWith(RobolectricTestRunner::class)
class AboutTest {

    private val address = "https://legacy.live/?SRC=pdf_app"
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity

    @Before
    fun setUp() {
        // As on a device: starting something no app answers to fails.
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).checkActivities(true)
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Chooses About from the menu and returns the dialog that comes up. */
    private fun openAbout(): Dialog {
        val toolbar = activity.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
        assertTrue("About is in the menu", toolbar.menu.performIdentifierAction(R.id.menu_about, 0))
        idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("About is on the screen", dialog)
        assertTrue(dialog.isShowing)
        return dialog
    }

    private fun text(dialog: Dialog): TextView = dialog.findViewById(R.id.aboutText)

    private fun links(view: TextView): Array<AboutText.Link> {
        val text = view.text as Spanned
        return text.getSpans(0, text.length, AboutText.Link::class.java)
    }

    /** A browser, as far as the system is concerned. */
    private fun installBrowser() {
        val browser = ComponentName("com.example.browser", "com.example.browser.Main")
        val packages = shadowOf(activity.packageManager)
        packages.addActivityIfNotPresent(browser)
        packages.addIntentFilterForActivity(
            browser,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
            },
        )
    }

    @Test
    fun theLastLineOfAboutNamesLegacyLiveWebAndLinksToIt() {
        val view = text(openAbout())
        val shown = view.text.toString()
        assertTrue("the app and its version come first: $shown", shown.startsWith("Legacy's Simple PDFs ${BuildConfig.VERSION_NAME}\n"))
        assertTrue("what the app does is still said", shown.contains("select, copy and highlight text"))
        assertTrue("the last line: $shown", shown.endsWith("\n\nBrought to you with love by Legacy Live Web"))

        val all = links(view)
        assertEquals("one link", 1, all.size)
        val spanned = view.text as Spanned
        assertEquals("the link is the name, not the whole line", "Legacy Live Web", shown.substring(spanned.getSpanStart(all[0]), spanned.getSpanEnd(all[0])))
        assertEquals(address, all[0].url)
        // a link in a text is only coloured unless the text is told to follow taps
        assertTrue("taps on the link are followed", view.movementMethod is LinkMovementMethod)
        assertEquals("nothing is wrong yet", View.GONE, view.rootView.findViewById<View>(R.id.aboutLinkError).visibility)
    }

    @Test
    fun aTapOnTheLinkHandsTheAddressToTheDevicesBrowser() {
        installBrowser()
        val dialog = openAbout()
        val view = text(dialog)
        links(view).single().onClick(view)
        idle()

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("something was started", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(Uri.parse(address), started.data)
        assertEquals("with the source the website is told", "pdf_app", started.data!!.getQueryParameter("SRC"))
        assertNull("no particular app is asked for: the reader's own browser opens it", started.component)
        assertNull(started.`package`)
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.aboutLinkError).visibility)
        assertTrue("About stays for when the reader comes back", dialog.isShowing)
    }

    @Test
    fun onADeviceWithNothingToOpenWebPagesTheDialogSaysSoAndGivesTheAddress() {
        val dialog = openAbout()
        val view = text(dialog)
        links(view).single().onClick(view)
        idle()

        assertNull("nothing was started", shadowOf(activity).nextStartedActivity)
        val error = dialog.findViewById<TextView>(R.id.aboutLinkError)
        assertEquals(View.VISIBLE, error.visibility)
        assertEquals("No app on this device can open web pages. The address is legacy.live", error.text.toString())
        assertTrue("the dialog is still there", dialog.isShowing)

        // once there is a browser, the same tap works and the complaint goes
        installBrowser()
        links(view).single().onClick(view)
        idle()
        assertEquals(Uri.parse(address), shadowOf(activity).nextStartedActivity.data)
        assertEquals(View.GONE, error.visibility)
    }

    @Test
    fun theLicencesAreStillReachedFromAbout() {
        val dialog = openAbout() as androidx.appcompat.app.AlertDialog
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick()
        idle()
        val licences = ShadowDialog.getLatestDialog()
        assertTrue("another dialog came up", licences !== dialog && licences.isShowing)
        assertTrue(licences.findViewById<TextView>(R.id.licenceText).text.contains("Apache License"))
    }
}
