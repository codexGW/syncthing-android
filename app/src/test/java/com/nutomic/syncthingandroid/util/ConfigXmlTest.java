package com.nutomic.syncthingandroid.util;

import org.junit.Test;
import org.mindrot.jbcrypt.BCrypt;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.StringReader;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ConfigXmlTest {

    private static Document parseXml(String xml) throws Exception {
        return DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(new InputSource(new StringReader(xml)));
    }

    private static Element directChild(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && tagName.equals(n.getNodeName())) {
                return (Element) n;
            }
        }
        return null;
    }

    @Test
    public void updateConfigDocument_updatesTopLevelFolderOnlyAndLeavesDefaultsUntouched() throws Exception {
        String xml = ""
                + "<configuration version=\"51\">"
                + "  <folder id=\"docs\" label=\"Docs\" path=\"/storage/emulated/0/Docs\" ignorePerms=\"false\">"
                + "    <hashers>0</hashers>"
                + "  </folder>"
                + "  <gui enabled=\"true\" tls=\"false\">"
                + "    <address>127.0.0.1:8384</address>"
                + "    <apikey>test-api-key-123456</apikey>"
                + "  </gui>"
                + "  <options>"
                + "    <listenAddress>default</listenAddress>"
                + "    <unackedNotificationID>fsWatcherNotification</unackedNotificationID>"
                + "  </options>"
                + "  <defaults>"
                + "    <folder id=\"\" label=\"\" path=\"~\" fsWatcherEnabled=\"true\" fsWatcherDelayS=\"10\" ignorePerms=\"false\">"
                + "      <hashers>0</hashers>"
                + "    </folder>"
                + "  </defaults>"
                + "</configuration>";

        Document doc = parseXml(xml);
        assertTrue(ConfigXml.updateConfigDocument(doc, true));

        Element root = doc.getDocumentElement();

        // Top-level <folder> is updated
        Element topFolder = directChild(root, "folder");
        assertNotNull(topFolder);
        assertEquals("docs", topFolder.getAttribute("id"));
        assertEquals("true", topFolder.getAttribute("ignorePerms"));
        Element topHashers = directChild(topFolder, "hashers");
        assertNotNull(topHashers);
        assertEquals("1", topHashers.getTextContent());

        // <defaults><folder> template must remain 100% untouched
        Element defaults = directChild(root, "defaults");
        assertNotNull(defaults);
        Element defaultsFolder = directChild(defaults, "folder");
        assertNotNull(defaultsFolder);
        assertEquals("", defaultsFolder.getAttribute("id"));
        assertEquals("~", defaultsFolder.getAttribute("path"));
        assertEquals("true", defaultsFolder.getAttribute("fsWatcherEnabled"));
        assertEquals("10", defaultsFolder.getAttribute("fsWatcherDelayS"));
        assertEquals("false", defaultsFolder.getAttribute("ignorePerms"));
        Element defaultsHashers = directChild(defaultsFolder, "hashers");
        assertNotNull(defaultsHashers);
        assertEquals("0", defaultsHashers.getTextContent());

        // <gui> gets tls=true, user=syncthing, and BCrypt password matching apikey
        Element gui = directChild(root, "gui");
        assertNotNull(gui);
        assertEquals("true", gui.getAttribute("tls"));
        Element user = directChild(gui, "user");
        assertNotNull(user);
        assertEquals("syncthing", user.getTextContent());
        Element password = directChild(gui, "password");
        assertNotNull(password);
        assertTrue(BCrypt.checkpw("test-api-key-123456", password.getTextContent()));

        // <options> must NOT have weakHashSelectionMethod written, and fsWatcherNotification is dismissed
        Element options = directChild(root, "options");
        assertNotNull(options);
        assertNull(directChild(options, "weakHashSelectionMethod"));
        assertEquals(0, options.getElementsByTagName("weakHashSelectionMethod").getLength());
        assertNull(directChild(options, "unackedNotificationID"));

        // Second pass should be a no-op
        assertFalse(ConfigXml.updateConfigDocument(doc, true));
    }

    @Test
    public void updateConfigDocument_freshV2ConfigWithZeroTopLevelFoldersDoesNotCrash() throws Exception {
        String xml = ""
                + "<configuration version=\"51\">"
                + "  <gui enabled=\"true\" tls=\"false\">"
                + "    <address>127.0.0.1:8384</address>"
                + "    <apikey>fresh-v2-key</apikey>"
                + "  </gui>"
                + "  <defaults>"
                + "    <folder id=\"\" path=\"~\" ignorePerms=\"false\">"
                + "      <hashers>0</hashers>"
                + "    </folder>"
                + "  </defaults>"
                + "</configuration>";

        Document doc = parseXml(xml);
        assertTrue(ConfigXml.updateConfigDocument(doc, true));

        Element root = doc.getDocumentElement();
        assertNull(directChild(root, "folder"));

        Element defaults = directChild(root, "defaults");
        assertNotNull(defaults);
        Element defaultsFolder = directChild(defaults, "folder");
        assertNotNull(defaultsFolder);
        assertEquals("", defaultsFolder.getAttribute("id"));
        assertEquals("~", defaultsFolder.getAttribute("path"));
        assertEquals("false", defaultsFolder.getAttribute("ignorePerms"));
        assertEquals("0", directChild(defaultsFolder, "hashers").getTextContent());
    }

    @Test
    public void extractDeviceId_trimsAndExtractsValidDeviceId() {
        String validId = "ABCDEFG-HIJKLMN-OPQRSTU-VWXYZ23-4567ABC-DEFGHIJ-KLMNOPQ-RSTUVWX";
        assertEquals(validId, ConfigXml.extractDeviceId(validId + "\n"));
        assertEquals(validId, ConfigXml.extractDeviceId("  " + validId + "\r\n"));
        assertEquals(validId, ConfigXml.extractDeviceId("INFO starting\n" + validId + "\n"));
        assertEquals("", ConfigXml.extractDeviceId(null));
    }
}
