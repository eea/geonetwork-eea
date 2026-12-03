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
package org.fao.geonet.listener.eea;

import jeeves.server.context.ServiceContext;
import org.fao.geonet.api.records.attachments.Sort;
import org.fao.geonet.api.records.attachments.Store;
import org.fao.geonet.domain.Group;
import org.fao.geonet.domain.Metadata;
import org.fao.geonet.domain.MetadataResource;
import org.fao.geonet.domain.MetadataResourceVisibility;
import org.fao.geonet.domain.MetadataType;
import org.fao.geonet.domain.OperationAllowedId;
import org.fao.geonet.domain.ReservedGroup;
import org.fao.geonet.domain.ReservedOperation;
import org.fao.geonet.events.history.RecordPrivilegesChangeEvent;
import org.fao.geonet.events.history.RecordUpdatedEvent;
import org.fao.geonet.events.md.MetadataPublished;
import org.fao.geonet.events.md.MetadataUnpublished;
import org.fao.geonet.kernel.SchemaManager;
import org.fao.geonet.kernel.datamanager.IMetadataIndexer;
import org.fao.geonet.kernel.datamanager.IMetadataOperations;
import org.fao.geonet.kernel.datamanager.IMetadataUtils;
import org.fao.geonet.kernel.schema.MetadataSchema;
import org.fao.geonet.kernel.schema.MetadataSchemaOperationFilter;
import org.fao.geonet.kernel.schema.SavedQuery;
import org.fao.geonet.kernel.schema.SchemaPlugin;
import org.fao.geonet.repository.GroupRepository;
import org.fao.geonet.repository.OperationAllowedRepository;
import org.jdom.Element;
import org.jdom.Namespace;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.intThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Checks {@link EeaResourceAccessListener} against what was agreed in
 * taskman #308677: internal records give file access to EIONET and EEA_STAFF,
 * restricted records to EEA_RESTRICTED (filled from sdi-admins), public records to everyone.
 *
 * <p>Privileges are kept in an in-memory table, so the tests check the final state
 * and not which calls the listener made.
 */
@RunWith(MockitoJUnitRunner.Silent.class)
public class EeaResourceAccessListenerTest {

    private static final int MD_ID = 42;
    private static final String UUID = "1f6b0b37-1d36-4a8e-9f3c-6f0b4a4e2a10";
    private static final int EIONET = 10;
    private static final int EEA_STAFF = 11;
    private static final int EEA_RESTRICTED = 12;
    private static final int SDI_INTERNAL = 20;
    private static final int ALL = ReservedGroup.all.getId();
    private static final int INTRANET = ReservedGroup.intranet.getId();
    private static final int VIEW = ReservedOperation.view.getId();
    private static final int DOWNLOAD = ReservedOperation.download.getId();

    private static final String WITHHELD_EMAIL = "staff.member@eea.europa.eu";
    private static final String PUBLIC_EMAIL = "info@eea.europa.eu";

    private static final List<Namespace> NAMESPACES = Arrays.asList(
        Namespace.getNamespace("mdb", "http://standards.iso.org/iso/19115/-3/mdb/2.0"),
        Namespace.getNamespace("mri", "http://standards.iso.org/iso/19115/-3/mri/1.0"),
        Namespace.getNamespace("cit", "http://standards.iso.org/iso/19115/-3/cit/2.0"),
        Namespace.getNamespace("mcc", "http://standards.iso.org/iso/19115/-3/mcc/1.0"),
        Namespace.getNamespace("gco", "http://standards.iso.org/iso/19115/-3/gco/1.0"));

    @Mock private IMetadataUtils metadataUtils;
    @Mock private IMetadataOperations metadataOperations;
    @Mock private IMetadataIndexer metadataIndexer;
    @Mock private SchemaManager schemaManager;
    @Mock private GroupRepository groupRepository;
    @Mock private OperationAllowedRepository operationAllowedRepository;
    @Mock private Store store;
    @Mock private ServiceContext context;
    @Mock private MetadataSchema schema;
    @Mock private SchemaPlugin schemaPlugin;

    @InjectMocks
    private EeaResourceAccessListener listener;

    private MockedStatic<ServiceContext> serviceContextStatic;

    /** In-memory operationallowed table. */
    private final Set<OperationAllowedId> privileges = new HashSet<>();

    @Before
    public void setUp() throws Exception {
        setField("enabled", true);
        setField("internalGroupNames", "EIONET, EEA_STAFF");
        setField("restrictedGroupNames", "EEA_RESTRICTED");
        setField("saveMetadataXml", true);

        serviceContextStatic = Mockito.mockStatic(ServiceContext.class);
        serviceContextStatic.when(ServiceContext::get).thenReturn(context);

        when(groupRepository.findByName("EIONET")).thenReturn(group(EIONET, "EIONET"));
        when(groupRepository.findByName("EEA_STAFF")).thenReturn(group(EEA_STAFF, "EEA_STAFF"));
        when(groupRepository.findByName("EEA_RESTRICTED")).thenReturn(group(EEA_RESTRICTED, "EEA_RESTRICTED"));

        when(operationAllowedRepository.existsById(any(OperationAllowedId.class)))
            .thenAnswer(i -> privileges.contains(i.getArgument(0)));
        when(metadataOperations.forceSetOperation(any(), eq(MD_ID), anyInt(), anyInt()))
            .thenAnswer(i -> privileges.add(id(i.getArgument(2), i.getArgument(3))));
        Mockito.doAnswer(i -> privileges.remove(id(i.getArgument(2), i.getArgument(3))))
            .when(metadataOperations).forceUnsetOperation(any(), eq(MD_ID), anyInt(), anyInt());

        SavedQuery resourceIdQuery = new SavedQuery();
        resourceIdQuery.setId(EeaResourceAccessListener.SAVED_QUERY);
        resourceIdQuery.setXpath("mdb:identificationInfo/*/mri:citation/*/cit:identifier/*/mcc:code/*"
            + "[contains(text(), '_p_') or contains(text(), '_i_') or contains(text(), '_r_')]/text()");
        when(schemaPlugin.getSavedQuery(EeaResourceAccessListener.SAVED_QUERY)).thenReturn(resourceIdQuery);
        when(schema.getSchemaPlugin()).thenReturn(schemaPlugin);
        when(schema.getNamespaces()).thenReturn(NAMESPACES);
        when(schema.queryString(eq(EeaResourceAccessListener.TITLE_SAVED_QUERY), any()))
            .thenReturn("Urban waste water treatment");
        when(schemaManager.getSchema("iso19115-3.2018")).thenReturn(schema);

        // The withheld filter of the iso19115-3.2018 schema-ident.xml, for a fix based on the schema filters.
        Element keepMarked = new Element("keepMarkedElement", "geonet", "http://www.fao.org/geonetwork");
        keepMarked.setAttribute("nilReason", "withheld", NAMESPACES.get(4));
        MetadataSchemaOperationFilter withheldFilter = new MetadataSchemaOperationFilter(
            ".//*[@gco:nilReason = 'withheld']", "$.*[?(@.nilReason == 'withheld')]", "editing", keepMarked);
        when(schema.getOperationFilter(ReservedOperation.editing)).thenReturn(withheldFilter);
        when(schema.getOperationFilter("editing")).thenReturn(withheldFilter);
    }

    @After
    public void tearDown() {
        serviceContextStatic.close();
    }

    // ---------------------------------------------------------------- download privileges

    @Test
    public void internalRecordGivesDownloadToEionetAndEeaStaffOnly() throws Exception {
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");
        // Existing records may still give download to ALL and intranet.
        grant(ALL, DOWNLOAD);
        grant(INTRANET, DOWNLOAD);
        grant(EEA_RESTRICTED, DOWNLOAD);

        closeEditingSession();

        assertTrue(hasDownload(EIONET));
        assertTrue(hasDownload(EEA_STAFF));
        assertFalse(hasDownload(ALL));
        assertFalse(hasDownload(INTRANET));
        assertFalse(hasDownload(EEA_RESTRICTED));
    }

    @Test
    public void restrictedRecordGivesDownloadToEeaRestrictedOnly() throws Exception {
        givenRecord("eea_climate-adapt_r_2081-2100_v01_r00");
        // Existing records may still give download to ALL and intranet.
        grant(ALL, DOWNLOAD);
        grant(INTRANET, DOWNLOAD);
        grant(EIONET, DOWNLOAD);
        grant(EEA_STAFF, DOWNLOAD);

        closeEditingSession();

        assertTrue(hasDownload(EEA_RESTRICTED));
        assertFalse(hasDownload(EIONET));
        assertFalse(hasDownload(EEA_STAFF));
        assertFalse(hasDownload(ALL));
        assertFalse(hasDownload(INTRANET));
    }

    /**
     * Raster identifiers carry "_r_" as the data type near the start
     * (copernicus_r_3035_..._i_...): the access kind is the one before the period and version.
     */
    @Test
    public void rasterIdentifierIsTypedByItsAccessSuffix() throws Exception {
        givenRecord("copernicus_r_3035_20_m_hrim-fc-cov1-2006_i_2005-2007_v01_r00");

        closeEditingSession();

        assertTrue(hasDownload(EIONET));
        assertTrue(hasDownload(EEA_STAFF));
        assertFalse(hasDownload(EEA_RESTRICTED));
    }

    @Test
    public void restrictedRasterIdentifierIsRestricted() throws Exception {
        givenRecord("eea_r_3035_10_m_protected-areas_r_2021_v01_r00");

        closeEditingSession();

        assertTrue(hasDownload(EEA_RESTRICTED));
        assertFalse(hasDownload(EIONET));
    }

    /**
     * Same detection as internal-data-privileges.sql, which looks for the pattern anywhere in the
     * value: an identifier with text before it (seen on datahub-dev) is still typed.
     */
    @Test
    public void identifierWithTextBeforeItIsTypedLikeThePrivilegesSql() throws Exception {
        givenRecord("Update the resource identifier. Duplicated from: eea_v_3035_100_k_mru-msfd2018_i_2018-2021_v03_r00");

        closeEditingSession();

        assertTrue(hasDownload(EIONET));
        assertTrue(hasDownload(EEA_STAFF));
    }

    /**
     * EIONET, EEA_STAFF and EEA_RESTRICTED don't exist in production before the move.
     * If the rule runs before they're created, it must still close the record:
     * no download for ALL or intranet, nothing granted to anyone else.
     */
    @Test
    public void internalRecordIsClosedEvenWhenGroupsDoNotExistYet() throws Exception {
        when(groupRepository.findByName(anyString())).thenReturn(null);
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");
        grant(ALL, DOWNLOAD);
        grant(INTRANET, DOWNLOAD);
        grant(SDI_INTERNAL, DOWNLOAD);

        closeEditingSession();

        assertFalse(hasDownload(ALL));
        assertFalse(hasDownload(INTRANET));
        assertTrue("Unmanaged groups keep their download", hasDownload(SDI_INTERNAL));
        verify(metadataOperations, never()).forceSetOperation(any(), anyInt(), anyInt(), anyInt());
    }

    @Test
    public void publishedPublicRecordGivesDownloadToAll() throws Exception {
        givenRecord("eea_land-cover_p_2018_v01_r00");
        grant(ALL, VIEW);
        grant(EIONET, DOWNLOAD);

        closeEditingSession();

        assertTrue(hasDownload(ALL));
        assertFalse(hasDownload(EIONET));
    }

    /**
     * C2: the usual flow is edit, save &amp; close, then publish. At save &amp; close ALL has
     * no view yet, so download for ALL must come with the publication.
     */
    @Test
    public void publicRecordClosedBeforePublicationGetsDownloadForAllWhenPublished() throws Exception {
        Metadata record = givenRecord("eea_land-cover_p_2018_v01_r00");

        closeEditingSession();
        assertFalse(hasDownload(ALL));

        grant(ALL, VIEW);
        listener.onPublished(new MetadataPublished(record));

        assertTrue("Published public record must be downloadable without a second edit",
            hasDownload(ALL));
    }

    @Test
    public void unpublishingPublicRecordRemovesDownloadForAll() throws Exception {
        Metadata record = givenRecord("eea_land-cover_p_2018_v01_r00");
        grant(ALL, VIEW);
        closeEditingSession();
        assertTrue(hasDownload(ALL));

        privileges.remove(id(ALL, VIEW));
        listener.onUnpublished(new MetadataUnpublished(record));

        assertFalse(hasDownload(ALL));
    }

    /**
     * Download for the managed groups follows the resource identifier,
     * even when an editor changes it by hand in the sharing panel.
     */
    @Test
    public void manualDownloadChangeOnManagedGroupIsReverted() throws Exception {
        givenRecord("eea_climate-adapt_r_2081-2100_v01_r00");
        closeEditingSession();

        grant(EIONET, DOWNLOAD);
        privileges.remove(id(EEA_RESTRICTED, DOWNLOAD));
        listener.onPrivilegesChanged(new RecordPrivilegesChangeEvent(MD_ID, 1, null, null));

        assertFalse(hasDownload(EIONET));
        assertTrue(hasDownload(EEA_RESTRICTED));
    }

    @Test
    public void publicationEventsAreIgnoredWhenFeatureIsDisabled() throws Exception {
        setField("enabled", false);
        Metadata record = givenRecord("eea_land-cover_p_2018_v01_r00");
        grant(ALL, VIEW);

        listener.onPublished(new MetadataPublished(record));

        verifyNoInteractions(metadataOperations, store);
    }

    @Test
    public void downloadForGroupsNotManagedByTheRuleIsKept() throws Exception {
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");
        grant(SDI_INTERNAL, DOWNLOAD);

        closeEditingSession();

        assertTrue(hasDownload(SDI_INTERNAL));
    }

    @Test
    public void onlyDownloadIsChanged() throws Exception {
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");
        grant(ALL, VIEW);
        grant(EIONET, VIEW);

        closeEditingSession();

        assertTrue(privileges.contains(id(ALL, VIEW)));
        assertTrue(privileges.contains(id(EIONET, VIEW)));
        verify(metadataOperations, never()).forceSetOperation(any(), anyInt(), anyInt(), intThat(op -> op != DOWNLOAD));
        verify(metadataOperations, never()).forceUnsetOperation(any(), anyInt(), anyInt(), intThat(op -> op != DOWNLOAD));
    }

    @Test
    public void recordWithoutEeaResourceIdentifierIsLeftAlone() throws Exception {
        givenRecord("some-other-identifier");
        grant(ALL, DOWNLOAD);

        closeEditingSession();

        assertTrue(hasDownload(ALL));
        verifyNoInteractions(metadataOperations, store);
    }

    @Test
    public void nothingHappensWhenFeatureIsDisabled() throws Exception {
        setField("enabled", false);
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");

        closeEditingSession();

        verifyNoInteractions(metadataUtils, metadataOperations, store);
    }

    // ---------------------------------------------------------------- file visibility

    @Test
    public void internalRecordMakesPublicFilesPrivate() throws Exception {
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");
        List<MetadataResource> files = Collections.singletonList(file("data.zip", MetadataResourceVisibility.PUBLIC));
        when(store.getResources(context, UUID, MetadataResourceVisibility.PUBLIC, null, true))
            .thenReturn(files);

        closeEditingSession();

        verify(store).patchResourceStatus(context, UUID, "data.zip", MetadataResourceVisibility.PRIVATE, true);
    }

    @Test
    public void publicRecordMakesPrivateFilesPublic() throws Exception {
        givenRecord("eea_land-cover_p_2018_v01_r00");
        grant(ALL, VIEW);
        List<MetadataResource> files = Collections.singletonList(file("data.zip", MetadataResourceVisibility.PRIVATE));
        when(store.getResources(context, UUID, MetadataResourceVisibility.PRIVATE, null, true))
            .thenReturn(files);

        closeEditingSession();

        verify(store).patchResourceStatus(context, UUID, "data.zip", MetadataResourceVisibility.PUBLIC, true);
    }

    // ---------------------------------------------------------------- saved XML copy

    @Test
    public void savedXmlCopyHasTheRecordVisibility() throws Exception {
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");

        closeEditingSession();

        verify(store).putResource(eq(context), eq(UUID), eq("Urban_waste_water_treatment_metadata_" + UUID + ".xml"),
            any(InputStream.class), any(), eq(MetadataResourceVisibility.PRIVATE), eq(true));
    }

    /**
     * C1: the XML copy is a file anyone with download can open (everyone for public records,
     * all Eionet members for internal ones). It must not contain what the catalogue hides
     * from users who can't edit the record (gco:nilReason="withheld").
     */
    @Test
    public void savedXmlCopyDoesNotContainWithheldElements() throws Exception {
        givenRecord("eea_land-cover_p_2018_v01_r00");
        grant(ALL, VIEW);
        AtomicReference<String> saved = new AtomicReference<>();
        when(store.putResource(any(), anyString(), anyString(), any(InputStream.class), any(),
            any(MetadataResourceVisibility.class), anyBoolean()))
            .thenAnswer(i -> {
                saved.set(new String(((InputStream) i.getArgument(3)).readAllBytes(), StandardCharsets.UTF_8));
                return null;
            });

        closeEditingSession();

        assertNotNull("The XML copy must be saved", saved.get());
        assertTrue(saved.get().contains(PUBLIC_EMAIL));
        assertFalse("Withheld contact leaked in the public XML copy: " + WITHHELD_EMAIL,
            saved.get().contains(WITHHELD_EMAIL));
        assertFalse("Withheld keyword leaked in the public XML copy",
            saved.get().contains("EEA internal keyword"));
    }

    @Test
    public void previousXmlCopiesAreReplaced() throws Exception {
        givenRecord("eea_uwwtd-disc-pts-fin_i_2022-2023_v10_r00");
        MetadataResource oldCopy = file("Old_title_metadata_" + UUID + ".xml", MetadataResourceVisibility.PUBLIC);
        when(store.getResources(eq(context), eq(UUID), any(Sort.class), any(), eq(true)))
            .thenReturn(Collections.singletonList(oldCopy));

        closeEditingSession();

        verify(store).delResource(context, UUID, MetadataResourceVisibility.PUBLIC, oldCopy.getFilename(), true);
    }

    // ---------------------------------------------------------------- file name

    @Test
    public void fileNameHasNoAccentsOrSpecialCharacters() {
        assertEquals("Qualite_de_l_eau_2020_metadata_" + UUID + ".xml",
            EeaResourceAccessListener.sanitizeAndTrimTitle("Qualité de l'eau / 2020", UUID));
    }

    @Test
    public void fileNameIsAtMost120Characters() {
        String name = EeaResourceAccessListener.sanitizeAndTrimTitle(String.join("", Collections.nCopies(300, "a")), UUID);
        assertEquals(120, name.length());
        assertTrue(name.endsWith("_metadata_" + UUID + ".xml"));
    }

    @Test
    public void fileNameWithoutTitleIsOnlyTheSuffix() {
        assertEquals("_metadata_" + UUID + ".xml", EeaResourceAccessListener.sanitizeAndTrimTitle(null, UUID));
    }

    @Test
    public void fileNameUuidOnlyKeepsLettersDigitsAndDashes() {
        assertEquals("x_metadata_a_b_c.xml", EeaResourceAccessListener.sanitizeAndTrimTitle("x", "a/b.c"));
    }

    // ---------------------------------------------------------------- helpers

    private void closeEditingSession() {
        listener.onApplicationEvent(new RecordUpdatedEvent(MD_ID, 1, "", ""));
    }

    private Metadata givenRecord(String resourceIdentifier) {
        String xml = "<mdb:MD_Metadata"
            + " xmlns:mdb=\"http://standards.iso.org/iso/19115/-3/mdb/2.0\""
            + " xmlns:mri=\"http://standards.iso.org/iso/19115/-3/mri/1.0\""
            + " xmlns:cit=\"http://standards.iso.org/iso/19115/-3/cit/2.0\""
            + " xmlns:mcc=\"http://standards.iso.org/iso/19115/-3/mcc/1.0\""
            + " xmlns:gco=\"http://standards.iso.org/iso/19115/-3/gco/1.0\">"
            + "<mdb:metadataIdentifier><mcc:MD_Identifier><mcc:code><gco:CharacterString>" + UUID
            + "</gco:CharacterString></mcc:code></mcc:MD_Identifier></mdb:metadataIdentifier>"
            + "<mdb:contact gco:nilReason=\"withheld\">" + contact(WITHHELD_EMAIL) + "</mdb:contact>"
            + "<mdb:contact>" + contact(PUBLIC_EMAIL) + "</mdb:contact>"
            + "<mdb:identificationInfo><mri:MD_DataIdentification><mri:citation><cit:CI_Citation>"
            + "<cit:title><gco:CharacterString>Urban waste water treatment</gco:CharacterString></cit:title>"
            + "<cit:identifier><mcc:MD_Identifier><mcc:code><gco:CharacterString>" + resourceIdentifier
            + "</gco:CharacterString></mcc:code></mcc:MD_Identifier></cit:identifier>"
            + "</cit:CI_Citation></mri:citation>"
            + "<mri:descriptiveKeywords gco:nilReason=\"withheld\"><mri:MD_Keywords><mri:keyword>"
            + "<gco:CharacterString>EEA internal keyword</gco:CharacterString>"
            + "</mri:keyword></mri:MD_Keywords></mri:descriptiveKeywords>"
            + "</mri:MD_DataIdentification></mdb:identificationInfo>"
            + "</mdb:MD_Metadata>";

        Metadata metadata = new Metadata();
        metadata.setId(MD_ID);
        metadata.setUuid(UUID);
        metadata.setData(xml);
        metadata.getDataInfo().setType(MetadataType.METADATA).setSchemaId("iso19115-3.2018");
        when(metadataUtils.findOne(MD_ID)).thenReturn(metadata);
        return metadata;
    }

    private static String contact(String email) {
        return "<cit:CI_Responsibility><cit:party><cit:CI_Organisation><cit:contactInfo><cit:CI_Contact>"
            + "<cit:address><cit:CI_Address><cit:electronicMailAddress><gco:CharacterString>" + email
            + "</gco:CharacterString></cit:electronicMailAddress></cit:CI_Address></cit:address>"
            + "</cit:CI_Contact></cit:contactInfo></cit:CI_Organisation></cit:party></cit:CI_Responsibility>";
    }

    private static Group group(int id, String name) {
        return new Group().setId(id).setName(name);
    }

    private static MetadataResource file(String name, MetadataResourceVisibility visibility) {
        MetadataResource resource = Mockito.mock(MetadataResource.class);
        when(resource.getFilename()).thenReturn(name);
        when(resource.getVisibility()).thenReturn(visibility);
        return resource;
    }

    private static OperationAllowedId id(int groupId, int operationId) {
        return new OperationAllowedId().setMetadataId(MD_ID).setGroupId(groupId).setOperationId(operationId);
    }

    private void grant(int groupId, int operationId) {
        privileges.add(id(groupId, operationId));
    }

    private boolean hasDownload(int groupId) {
        return privileges.contains(id(groupId, DOWNLOAD));
    }

    private void setField(String name, Object value) throws Exception {
        Field field = EeaResourceAccessListener.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(listener, value);
    }
}
