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
package org.fao.geonet.kernel.harvest.harvester.thredds;

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import thredds.catalog.InvCatalogFactory;
import thredds.catalog.InvCatalogImpl;
import thredds.catalog.InvCatalogRef;
import thredds.catalog.InvDataset;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SafeInvCatalogFactoryTest {
    private static final String NAMESPACE = "http://www.unidata.ucar.edu/namespaces/thredds/InvCatalog/v1.0";
    private static final String SECRET = "content of the external entity";

    private final Map<String, String> documents = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String baseUrl;

    @Before
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path);
            byte[] body = documents.getOrDefault(path, "").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(documents.containsKey(path) ? 200 : 404, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.getAddress().getPort();
        documents.put("/secret", SECRET);
    }

    @After
    public void stopServer() {
        server.stop(0);
    }

    @Test
    public void readsCatalogLikeTheDefaultFactory() throws Exception {
        documents.put("/catalog.xml", catalog("",
            "<service name='odap' serviceType='OPENDAP' base='/dodsC/'/>"
                + "<dataset name='top'><metadata inherited='true'><serviceName>odap</serviceName>"
                + "<documentation type='summary'>Sea &amp; ice</documentation></metadata>"
                + "<dataset name='child' ID='child' urlPath='child.nc'/></dataset>"));

        InvCatalogFactory factory = new SafeInvCatalogFactory("default", true);
        InvCatalogImpl catalog = read(factory, "/catalog.xml");
        InvCatalogFactory defaultFactory = new InvCatalogFactory("default", true);

        assertValid(catalog);
        assertEquals("child", catalog.getDatasets().get(0).getDatasets().get(0).getName());
        assertEquals(defaultFactory.writeXML(read(defaultFactory, "/catalog.xml")), factory.writeXML(catalog));
    }

    @Test
    public void readsReferencedCatalogsAndLinkedMetadata() {
        documents.put("/catalog.xml", catalog("", "<dataset name='top'><catalogRef xlink:title='sub' xlink:href='sub/catalog.xml' name=''/></dataset>"));
        documents.put("/sub/catalog.xml", catalog("",
            "<dataset name='sub'><metadata xlink:href='metadata.xml' xlink:title='m' metadataType='THREDDS'/><dataset name='leaf'/></dataset>"));
        documents.put("/sub/metadata.xml", metadata("", "linked summary"));

        InvCatalogImpl catalog = read(new SafeInvCatalogFactory("default", true), "/catalog.xml");
        assertValid(catalog);

        InvCatalogRef ref = (InvCatalogRef) catalog.getDatasets().get(0).getDatasets().get(0);
        InvDataset proxy = ref.getProxyDataset();
        assertEquals("sub", proxy.getName());
        assertEquals("leaf", ref.getDatasets().get(0).getName());
        assertEquals("linked summary", proxy.getDocumentation().get(0).getInlineContent().trim());

        // The harvester releases the references once crawled.
        ref.release();
        assertEquals("sub", ref.getProxyDataset().getName());
    }

    @Test
    public void expandsInternalEntities() {
        documents.put("/catalog.xml", catalog("<!DOCTYPE catalog [<!ENTITY e 'internal'>]>",
            "<dataset name='top'><documentation type='summary'>&e;</documentation></dataset>"));

        InvCatalogImpl catalog = read(new SafeInvCatalogFactory("default", false), "/catalog.xml");

        assertEquals("internal", catalog.getDatasets().get(0).getDocumentation().get(0).getInlineContent().trim());
    }

    @Test
    public void ignoresExternalEntitiesOfCatalog() {
        for (String doctype : externalDoctypes("catalog")) {
            documents.put("/catalog.xml", catalog(doctype, "<dataset name='top'><documentation type='summary'>" + reference(doctype) + "</documentation></dataset>"));
            assertNoExternalAccess(read(new SafeInvCatalogFactory("default", true), "/catalog.xml"));
        }
    }

    /**
     * The library uses a default converter for the namespaces it does not know.
     */
    @Test
    public void ignoresExternalEntitiesOfCatalogInUnknownNamespace() {
        documents.put("/metadata.xml", metadata(externalDoctypes("metadata")[0], "&e;"));
        documents.put("/catalog.xml", "<catalog xmlns='http://example.org/unknown' name='test'>"
            + "<dataset xmlns='" + NAMESPACE + "' xmlns:xlink='http://www.w3.org/1999/xlink' name='top'>"
            + "<metadata xlink:href='metadata.xml' xlink:title='m' metadataType='THREDDS'/></dataset></catalog>");

        assertNoExternalAccess(read(new SafeInvCatalogFactory("default", false), "/catalog.xml"));
        assertTrue(requests.toString(), requests.contains("/metadata.xml"));
    }

    @Test
    public void ignoresExternalEntitiesOfReferencedCatalog() {
        for (String doctype : externalDoctypes("catalog")) {
            // Same name as the reference and a nested reference as top dataset, see Harvester.crawlDatasets
            documents.put("/catalog.xml", catalog("", "<catalogRef xlink:title='sub' xlink:href='sub.xml' name=''/>"));
            documents.put("/sub.xml", catalog(doctype, "<catalogRef xlink:title='sub' xlink:href='nested.xml' name=''/>"));
            documents.put("/nested.xml", catalog(doctype, "<dataset name='sub'><documentation type='summary'>" + reference(doctype) + "</documentation></dataset>"));
            requests.clear();
            assertNoExternalAccess(read(new SafeInvCatalogFactory("default", true), "/catalog.xml"));
            assertTrue(requests.toString(), requests.contains("/nested.xml"));
        }
    }

    @Test
    public void ignoresExternalEntitiesOfLinkedMetadata() {
        for (String doctype : externalDoctypes("metadata")) {
            documents.put("/catalog.xml", catalog("", "<dataset name='top'><metadata xlink:href='metadata.xml' xlink:title='m' metadataType='THREDDS'/></dataset>"));
            documents.put("/metadata.xml", metadata(doctype, reference(doctype)));
            requests.clear();
            assertNoExternalAccess(read(new SafeInvCatalogFactory("default", true), "/catalog.xml"));
            assertTrue(requests.toString(), requests.contains("/metadata.xml"));
        }
    }

    /**
     * On failure, the library must not read the catalog again with its own factory.
     */
    @Test
    public void doesNotFallBackToDefaultFactoryWhenReferencedCatalogIsInvalid() {
        String doctype = externalDoctypes("catalog")[1];
        documents.put("/catalog.xml", catalog("", "<dataset name='top'><catalogRef xlink:title='sub' xlink:href='sub.xml' name=''/></dataset>"));
        for (String invalid : new String[]{
            catalog(doctype, ""), // no dataset
            doctype.replace("DOCTYPE catalog", "DOCTYPE other") + "<other/>", // not a catalog
            doctype + "<catalog>", // not well-formed
        }) {
            documents.put("/sub.xml", invalid);
            requests.clear();
            assertNoExternalAccess(read(new SafeInvCatalogFactory("default", true), "/catalog.xml"));
            assertTrue(requests.toString(), requests.contains("/sub.xml"));
        }
    }

    @Test
    public void reportsUnreadableCatalog() {
        documents.put("/invalid.xml", "<catalog>");

        for (String path : new String[]{"/missing.xml", "/invalid.xml"}) {
            InvCatalogImpl catalog = read(new SafeInvCatalogFactory("default", true), path);
            StringBuilder messages = new StringBuilder();
            assertFalse(catalog.check(messages, true));
            assertTrue(messages.toString(), messages.toString().contains(path));
        }
    }

    /**
     * Uses the catalog like the harvester does, then checks that none of the external entities were loaded.
     */
    private void assertNoExternalAccess(InvCatalogImpl catalog) {
        StringBuilder content = new StringBuilder();
        catalog.check(content, true);
        catalog.getDatasets().forEach(dataset -> crawl(dataset, content));

        assertFalse(requests.toString(), requests.contains("/secret"));
        assertFalse(content.toString(), content.toString().contains(SECRET));
    }

    private void crawl(InvDataset dataset, StringBuilder content) {
        if (dataset instanceof InvCatalogRef) {
            crawl(((InvCatalogRef) dataset).getProxyDataset(), content);
        }
        dataset.getDocumentation().forEach(documentation -> content.append(documentation.getInlineContent()));
        if (dataset.hasNestedDatasets()) {
            dataset.getDatasets().forEach(child -> crawl(child, content));
        }
    }

    private InvCatalogImpl read(InvCatalogFactory factory, String path) {
        return factory.readXML(baseUrl + path);
    }

    private static void assertValid(InvCatalogImpl catalog) {
        StringBuilder messages = new StringBuilder();
        assertTrue(messages.toString(), catalog.check(messages, true));
    }

    private String[] externalDoctypes(String root) {
        return new String[]{
            "<!DOCTYPE " + root + " [<!ENTITY e SYSTEM '" + baseUrl + "/secret'>]>",
            "<!DOCTYPE " + root + " [<!ENTITY % p SYSTEM '" + baseUrl + "/secret'> %p;]>",
            "<!DOCTYPE " + root + " SYSTEM '" + baseUrl + "/secret'>"
        };
    }

    private static String reference(String doctype) {
        return doctype.contains("ENTITY e ") ? "&e;" : "";
    }

    private static String catalog(String doctype, String content) {
        return doctype + "<catalog xmlns='" + NAMESPACE + "' xmlns:xlink='http://www.w3.org/1999/xlink' name='test' version='1.0.1'>" + content + "</catalog>";
    }

    private static String metadata(String doctype, String summary) {
        return doctype + "<metadata xmlns='" + NAMESPACE + "'><documentation type='summary'>" + summary + "</documentation></metadata>";
    }
}
