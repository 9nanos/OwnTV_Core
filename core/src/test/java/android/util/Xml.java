package android.util;

import org.kxml2.io.KXmlParser;
import org.xmlpull.v1.XmlPullParser;

/**
 * Test-only stand-in for the framework class. The android.jar stub returns null from every method
 * under isReturnDefaultValues, so Core's XMLTV parser could not run on the JVM. Devices hand out
 * KXmlParser here, so the tests get the same parser, relaxed mode included.
 */
public final class Xml {
    private Xml() {}

    public static XmlPullParser newPullParser() {
        return new KXmlParser();
    }
}
