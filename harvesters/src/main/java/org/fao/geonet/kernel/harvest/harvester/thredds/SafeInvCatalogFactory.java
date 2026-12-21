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

import org.fao.geonet.constants.Geonet;
import org.fao.geonet.utils.Log;
import org.jdom2.Document;
import org.jdom2.Element;
import org.jdom2.JDOMException;
import org.jdom2.input.SAXBuilder;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import thredds.catalog.CatalogSetCallback;
import thredds.catalog.InvCatalogFactory;
import thredds.catalog.InvCatalogImpl;
import thredds.catalog.InvCatalogRef;
import thredds.catalog.InvDataset;
import thredds.catalog.InvDatasetImpl;
import thredds.catalog.XMLEntityResolver;
import thredds.catalog.parser.jdom.InvCatalogFactory10;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URI;
import java.util.Collections;
import java.util.List;

/**
 * Reads THREDDS catalogs without loading the external entities they declare (XXE).
 * <p>
 * The netcdf library parses XML in 3 places, all of them loading external entities: the catalog itself,
 * the catalogs it references ({@link InvCatalogRef}, which creates its own default factory) and the
 * metadata documents it links to. They are all covered here, so the datasets of a catalog read with
 * this factory can be safely crawled.
 */
class SafeInvCatalogFactory extends InvCatalogFactory {

    private static final CatalogSetCallback NO_CALLBACK = new CatalogSetCallback() {
        @Override
        public void setCatalog(InvCatalogImpl catalog) {
            // The reference keeps the catalog.
        }

        @Override
        public void failed() {
            // The state of the reference is checked after the call.
        }
    };

    private final SafeCatalogConverter converter = new SafeCatalogConverter();
    private final boolean validate;

    SafeInvCatalogFactory(String name, boolean validate) {
        super(name, validate);
        this.validate = validate;
    }

    /**
     * Like the parent method, never throws an exception: a catalog which can't be read has a fatal error.
     */
    @Override
    public InvCatalogImpl readXML(URI uri) {
        return read(uri, builder -> builder.build(uri.toURL()));
    }

    @Override
    public InvCatalogImpl readXML(StringReader catalog, URI uri) {
        return read(uri, builder -> builder.build(catalog));
    }

    @Override
    public InvCatalogImpl readXML(InputStream catalog, URI uri) {
        return read(uri, builder -> builder.build(catalog));
    }

    @Override
    public InvCatalogImpl readXML(Document document, URI uri) {
        // The parent falls back to its own converter when there is none for the namespace.
        registerCatalogConverter(document.getRootElement().getNamespaceURI(), converter);
        return super.readXML(document, uri);
    }

    private InvCatalogImpl read(URI uri, DocumentReader reader) {
        XMLEntityResolver messages = new XMLEntityResolver(validate);
        try {
            Document document = reader.read(withoutExternalEntities(messages.getSAXBuilder(), messages));
            if (messages.getFatalMessages().length() == 0) {
                InvCatalogImpl catalog = readXML(document, uri);
                append(catalog, messages.getErrorMessages());
                append(catalog, messages.getWarningMessages());
                return catalog;
            }
            return unreadable(uri, messages.getFatalMessages().toString());
        } catch (Exception e) {
            return unreadable(uri, String.format("%s %s%n fatalMessages=%s%n errMessages=%s%n warnMessages=%s",
                e.getClass().getName(), e.getMessage(),
                messages.getFatalMessages(), messages.getErrorMessages(), messages.getWarningMessages()));
        }
    }

    private static void append(InvCatalogImpl catalog, StringBuilder messages) {
        if (messages.length() > 0) {
            catalog.appendErrorMessage(messages.toString(), false);
        }
    }

    private static InvCatalogImpl unreadable(URI uri, String cause) {
        InvCatalogImpl catalog = new InvCatalogImpl(uri.toString(), null, null);
        catalog.appendErrorMessage(String.format("**Fatal: failed to read catalog %s%n%s%n", uri, cause), true);
        return catalog;
    }

    /**
     * Only resolves the entities known by the library, from its local copies. The others are replaced by an
     * empty content. An entity resolver is used because, depending on its version, JDOM overrides the
     * parser features which disable external entities (CVE-2021-33813).
     */
    private static SAXBuilder withoutExternalEntities(SAXBuilder builder, EntityResolver knownEntities) {
        builder.setEntityResolver((publicId, systemId) -> {
            InputSource known = knownEntities.resolveEntity(publicId, systemId);
            if (known != null) {
                return known;
            }
            Log.warning(Geonet.HARVESTER, "THREDDS harvester ignored the external entity " + systemId);
            return new InputSource(new StringReader(""));
        });
        return builder;
    }

    @FunctionalInterface
    private interface DocumentReader {
        Document read(SAXBuilder builder) throws JDOMException, IOException;
    }

    private class SafeCatalogConverter extends InvCatalogFactory10 {

        @Override
        protected InvCatalogRef readCatalogRef(InvCatalogImpl catalog, InvDatasetImpl parent, Element element, URI baseUri) {
            String title = element.getAttributeValue("title", XMLEntityResolver.xlinkNS);
            InvCatalogRef ref = new SafeInvCatalogRef(parent,
                title == null ? element.getAttributeValue("name") : title,
                element.getAttributeValue("href", XMLEntityResolver.xlinkNS));
            readDatasetInfo(catalog, ref, element, baseUri);
            return ref;
        }

        @Override
        public Object readMetadataContentFromURL(InvDataset dataset, URI uri) throws IOException {
            try {
                Document document = withoutExternalEntities(new SAXBuilder(), new XMLEntityResolver(false)).build(uri.toURL());
                return readMetadataContent(dataset, document.getRootElement());
            } catch (JDOMException e) {
                throw new IOException(e.getMessage(), e);
            }
        }
    }

    /**
     * A reference to a catalog, read on first access using this factory.
     */
    private class SafeInvCatalogRef extends InvCatalogRef {

        SafeInvCatalogRef(InvDatasetImpl parent, String title, String href) {
            super(parent, title, href);
        }

        @Override
        public InvDatasetImpl getProxyDataset() {
            return load() ? super.getProxyDataset() : new InvDatasetImpl(null, "ERROR OPENING");
        }

        @Override
        public List<InvDataset> getDatasets() {
            return load() ? super.getDatasets() : Collections.emptyList();
        }

        /**
         * @return false if the catalog can't be read. The parent methods must not be called in that case as
         * they would read it again with the default factory.
         */
        private boolean load() {
            if (!isRead()) {
                // Despite its name, returns once the catalog is read.
                readAsynch(SafeInvCatalogFactory.this, NO_CALLBACK);
            }
            return isRead();
        }
    }
}
