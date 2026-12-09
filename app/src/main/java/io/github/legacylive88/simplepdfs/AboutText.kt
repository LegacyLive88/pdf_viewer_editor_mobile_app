package io.github.legacylive88.simplepdfs

import android.content.Context
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.URLSpan
import android.view.View

/**
 * The text of "About": what the app is and, as its last line, who it comes from – with a link
 * to their website.
 *
 * The app itself never goes online. A link is an address that is handed to whatever the device
 * has for opening web pages, and only when the reader taps it.
 */
internal object AboutText {

    /**
     * A link in the text. Tapping it hands its address to [open] instead of starting something
     * itself, so that the screen can say so when the device has nothing to open it with: left
     * to itself, a link in a text does nothing at all then.
     */
    class Link(url: String, private val open: (String) -> Unit) : URLSpan(url) {
        override fun onClick(widget: View) = open(url)
    }

    /**
     * @param version the version to show after the app's name
     * @param open called with the address of a link when the reader taps it
     */
    fun build(context: Context, version: String, open: (String) -> Unit): CharSequence {
        val text = SpannableStringBuilder(
            context.getString(R.string.about_body, context.getString(R.string.app_name), version),
        )
        // The last line is kept as a text with a link in it (strings.xml), so that a translation
        // can put the link wherever its sentence needs it.
        val credit = SpannableString(context.getText(R.string.about_credit))
        for (link in credit.getSpans(0, credit.length, URLSpan::class.java)) {
            val start = credit.getSpanStart(link)
            val end = credit.getSpanEnd(link)
            val flags = credit.getSpanFlags(link)
            credit.removeSpan(link)
            credit.setSpan(Link(link.url, open), start, end, flags)
        }
        return text.append("\n\n").append(credit)
    }
}
