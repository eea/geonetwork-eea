/*
 * Copyright (C) 2001-2026 Food and Agriculture Organization of the
 * United Nations (FAO-UN), United Nations World Food Programme (WFP)
 * and United Nations Environment Programme (UNEP)
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or (at
 * your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301, USA
 *
 * Contact: Jeroen Ticheler - FAO - Viale delle Terme di Caracalla 2,
 * Rome - Italy. email: geonetwork@osgeo.org
 */
package org.fao.geonet.schemas;

import org.fao.geonet.schema.iso19115_3_2018.ISO19115_3_2018SchemaPlugin;
import org.fao.geonet.utils.Xml;
import org.jdom.Attribute;
import org.jdom.Element;
import org.jdom.Namespace;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * EEA / process/eea-add-datasharelink.xsl and who can see the link it adds.
 *
 * <p>Taskman #308677: EEA Staff and Eionet members get access to the files of internal
 * records. They are RegisteredUser in EEA_STAFF / EIONET, so the listener gives them
 * download but not editing. The /data/{uuid} link must survive the schema's
 * privilege filters (schema-ident.xml) for such a user, otherwise they never reach the files.
 *
 * <p>The filters are applied here the way XmlSerializer.removeHiddenElements does,
 * for a user with the given operations on the record.
 */
public class EeaAddDataShareLinkProcessTest extends XslProcessTest {

    private static final String UUID = "da165110-88fd-11da-a88f-000d939bc5d8";
    private static final Namespace GNS = Namespace.getNamespace("http://geonetwork-opensource.org/schemas/schema-ident");

    public EeaAddDataShareLinkProcessTest() {
        super();
        this.setXslFilename("process/eea-add-datasharelink.xsl");
        this.setXmlFilename("input.xml");
        this.setNs(ISO19115_3_2018SchemaPlugin.allNamespaces);
    }

    @Test
    public void internalRecordLinkIsVisibleToUserWithDownloadOnly() throws Exception {
        Element record = recordWithLink("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");

        Element seen = asSeenBy(record, "view", "download");

        assertEquals("Eionet / EEA Staff members (download, no editing) must see the data link of internal records",
            1, countDataLinks(seen));
    }

    @Test
    public void restrictedRecordLinkIsVisibleToUserWithDownloadOnly() throws Exception {
        Element record = recordWithLink("eea_climate-adapt_r_2081-2100_v01_r00");

        Element seen = asSeenBy(record, "view", "download");

        assertEquals("EEA_RESTRICTED members (download, no editing) must see the data link of restricted records",
            1, countDataLinks(seen));
    }

    @Test
    public void publicRecordLinkIsVisibleToEveryone() throws Exception {
        Element record = recordWithLink("eea_land-cover_p_2018_v01_r00");

        Element seen = asSeenBy(record, "view", "download");

        assertEquals(1, countDataLinks(seen));
    }

    @Test
    public void linkIsAddedOnlyOnce() throws Exception {
        Element record = recordWithLink("eea_land-cover_p_2018_v01_r00");

        Element again = Xml.transform(record, xslFile);

        assertEquals(1, countDataLinks(again));
    }

    @Test
    public void noLinkWithoutEeaResourceIdentifier() throws Exception {
        Element record = Xml.transform(Xml.loadFile(xmlFile), xslFile);

        assertEquals(0, countDataLinks(record));
    }

    // ---------------------------------------------------------------- helpers

    private void addResourceIdentifier(Element record, String resourceIdentifier) throws Exception {
        Element citation = (Element) Xml.selectSingle(record,
            "mdb:identificationInfo/*/mri:citation/cit:CI_Citation", namespaces());
        citation.addContent(new Element("identifier", ns("cit"))
            .addContent(new Element("MD_Identifier", ns("mcc"))
                .addContent(new Element("code", ns("mcc"))
                    .addContent(new Element("CharacterString", ns("gco")).setText(resourceIdentifier)))));
    }

    private Element recordWithLink(String resourceIdentifier) throws Exception {
        Element record = Xml.loadFile(xmlFile);
        addResourceIdentifier(record, resourceIdentifier);

        Element result = Xml.transform(record, xslFile);
        assertEquals("Precondition: the process adds the data link", 1, countDataLinks(result));
        return result;
    }

    /**
     * Apply each filter of schema-ident.xml whose ifNotOperation the user doesn't have.
     */
    private Element asSeenBy(Element record, String... userOperations) throws Exception {
        Set<String> operations = new HashSet<>(Arrays.asList(userOperations));
        Element copy = (Element) record.clone();
        Element schemaIdent = Xml.loadFile(Paths.get(getClass().getClassLoader().getResource("schema-ident.xml").toURI()));
        for (Object o : schemaIdent.getChild("filters", GNS).getChildren("filter", GNS)) {
            Element filter = (Element) o;
            if (operations.contains(filter.getAttributeValue("ifNotOperation"))) {
                continue;
            }
            Element mark = filter.getChild("keepMarkedElement", GNS);
            for (Object node : Xml.selectNodes(copy, filter.getAttributeValue("xpath"), namespaces())) {
                Element element = (Element) node;
                if (mark == null) {
                    element.detach();
                } else {
                    element.removeContent();
                    for (Object a : new ArrayList<>(element.getAttributes())) {
                        ((Attribute) a).detach();
                    }
                    for (Object a : mark.getAttributes()) {
                        element.setAttribute((Attribute) ((Attribute) a).clone());
                    }
                }
            }
        }
        return copy;
    }

    private int countDataLinks(Element record) throws Exception {
        return Xml.selectNodes(record,
            ".//mrd:onLine/*/cit:linkage/gco:CharacterString[contains(., '/data/" + UUID + "')]",
            namespaces()).size();
    }

    private Namespace ns(String prefix) {
        return Namespace.getNamespace(prefix, ns.get(prefix));
    }

    private List<Namespace> namespaces() {
        return new ArrayList<>(ISO19115_3_2018SchemaPlugin.allNamespaces);
    }
}
