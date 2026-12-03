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
import org.apache.commons.lang3.StringUtils;
import org.fao.geonet.api.records.attachments.Store;
import org.fao.geonet.constants.Geonet;
import org.fao.geonet.domain.AbstractMetadata;
import org.fao.geonet.domain.Group;
import org.fao.geonet.domain.MetadataDraft;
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
import org.fao.geonet.kernel.XmlSerializer;
import org.fao.geonet.kernel.datamanager.IMetadataIndexer;
import org.fao.geonet.kernel.datamanager.IMetadataOperations;
import org.fao.geonet.kernel.datamanager.IMetadataUtils;
import org.fao.geonet.kernel.schema.MetadataOperationFilterType;
import org.fao.geonet.kernel.schema.MetadataSchema;
import org.fao.geonet.kernel.schema.SavedQuery;
import org.fao.geonet.kernel.search.IndexingMode;
import org.fao.geonet.kernel.search.submission.DirectIndexSubmitter;
import org.fao.geonet.repository.GroupRepository;
import org.fao.geonet.repository.OperationAllowedRepository;
import org.fao.geonet.utils.Log;
import org.fao.geonet.utils.Xml;
import org.jdom.Element;
import org.jdom.Namespace;
import org.jdom.Text;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * EEA / Set download privileges and file store access from the resource identifier.
 *
 * <p>Triggered by {@link RecordUpdatedEvent}, which is published when an editing session
 * is closed (save &amp; close), when a draft is approved and on batch edits, and by
 * {@link MetadataPublished}, {@link MetadataUnpublished} and {@link RecordPrivilegesChangeEvent},
 * because download for ALL depends on the record being published.
 *
 * <p>The resource identifier (extracted with the {@code eea-resourceid-get} saved query),
 * e.g. {@code ..._uwwtd-disc-pts-fin_i_2022-2023_v10_r00}, carries the access kind:
 * <ul>
 * <li>{@code _p_}: public. Download for ALL, only if the record is published (ALL has view).</li>
 * <li>{@code _i_}: internal. Download for the internal groups (eg. EIONET, EEA_STAFF).</li>
 * <li>{@code _r_}: restricted. Download for the restricted groups (eg. EEA_RESTRICTED).</li>
 * </ul>
 *
 * <p>Only download changes: view and dynamic (interactive map) privileges are untouched,
 * so records stay visible. Download for other groups is not modified. Uploaded files
 * are made public for public records, private for internal and restricted records.
 *
 * <p>If {@code eea.resourceaccess.metadataxml.enabled}, the record is also saved as
 * XML in its files ({title}_metadata_{uuid}.xml), with the same visibility and
 * without any withheld element.
 */
@Component
public class EeaResourceAccessListener implements ApplicationListener<RecordUpdatedEvent> {

    public static final String SAVED_QUERY = "eea-resourceid-get";

    private static final Pattern RESOURCE_ID_KIND =
        Pattern.compile("_([pir])_[^_]+_v[0-9]+_r[0-9]+$");

    @Value("${eea.resourceaccess.enabled}")
    private boolean enabled;

    @Value("${eea.resourceaccess.groups.internal}")
    private String internalGroupNames;

    @Value("${eea.resourceaccess.groups.restricted}")
    private String restrictedGroupNames;

    @Value("${eea.resourceaccess.metadataxml.enabled}")
    private boolean saveMetadataXml;

    public static final String TITLE_SAVED_QUERY = "eea-title-default-get";

    private static final String METADATA_XML_SUFFIX_PATTERN = "_metadata_%s.xml";

    @Autowired
    private IMetadataUtils metadataUtils;

    @Autowired
    private IMetadataOperations metadataOperations;

    @Autowired
    private IMetadataIndexer metadataIndexer;

    @Autowired
    private SchemaManager schemaManager;

    @Autowired
    private GroupRepository groupRepository;

    @Autowired
    private OperationAllowedRepository operationAllowedRepository;

    @Autowired
    @Qualifier("resourceStore")
    private Store store;

    @Override
    public void onApplicationEvent(RecordUpdatedEvent event) {
        run(event.getMdId());
    }

    /**
     * Publication usually happens after the editing session is closed: download for ALL
     * depends on ALL having view, so the rule must run again.
     *
     * <p>Publish and unpublish events are fired in the middle of the privileges update
     * (eg. the sharing panel sets view, then unsets download for ALL). Running before commit
     * applies the rule once all privileges are set.
     */
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void onPublished(MetadataPublished event) {
        run(event.getMd() == null ? null : event.getMd().getId());
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void onUnpublished(MetadataUnpublished event) {
        run(event.getMd() == null ? null : event.getMd().getId());
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void onPrivilegesChanged(RecordPrivilegesChangeEvent event) {
        run(event.getMdId());
    }

    private void run(Number metadataId) {
        if (!enabled || metadataId == null) {
            return;
        }
        try {
            apply(metadataId.intValue());
        } catch (Exception e) {
            // Never break the editing session or the privileges update because of this rule.
            Log.error(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: error while setting access for record %s. Error is: %s",
                metadataId, e.getMessage()), e);
        }
    }

    private void apply(int metadataId) throws Exception {
        AbstractMetadata metadata = metadataUtils.findOne(metadataId);
        if (metadata == null || metadata.getDataInfo().getType() != MetadataType.METADATA) {
            return;
        }

        String kind = getKind(metadata);
        if (kind == null) {
            return;
        }

        ServiceContext context = ServiceContext.get();
        int download = ReservedOperation.download.getId();
        int all = ReservedGroup.all.getId();

        Set<Integer> internalGroups = getGroupIds(internalGroupNames);
        Set<Integer> restrictedGroups = getGroupIds(restrictedGroupNames);

        // Groups which must have download for this kind of record
        Set<Integer> downloadGroups = new LinkedHashSet<>();
        if ("p".equals(kind) && hasOperation(metadataId, all, ReservedOperation.view.getId())) {
            downloadGroups.add(all);
        } else if ("i".equals(kind)) {
            downloadGroups.addAll(internalGroups);
        } else if ("r".equals(kind)) {
            downloadGroups.addAll(restrictedGroups);
        }

        // Groups managed by this rule. Download for other groups (eg. SDI_INTERNAL) is kept.
        Set<Integer> managedGroups = new LinkedHashSet<>();
        managedGroups.add(all);
        managedGroups.add(ReservedGroup.intranet.getId());
        managedGroups.addAll(internalGroups);
        managedGroups.addAll(restrictedGroups);

        boolean changed = false;
        for (Integer groupId : managedGroups) {
            boolean expected = downloadGroups.contains(groupId);
            boolean current = hasOperation(metadataId, groupId, download);
            if (expected && !current) {
                metadataOperations.forceSetOperation(context, metadataId, groupId, download);
                changed = true;
            } else if (!expected && current) {
                metadataOperations.forceUnsetOperation(context, metadataId, groupId, download);
                changed = true;
            }
        }

        MetadataResourceVisibility filesVisibility = "p".equals(kind)
            ? MetadataResourceVisibility.PUBLIC
            : MetadataResourceVisibility.PRIVATE;
        setFilesVisibility(context, metadata, filesVisibility);

        if (saveMetadataXml) {
            saveMetadataXml(context, metadata, filesVisibility);
        }

        Log.info(Geonet.DATA_MANAGER, String.format(
            "EEA resource access: record %s (%s) is '%s'. Download for group(s) %s.%s",
            metadata.getUuid(), metadataId, kind, downloadGroups,
            changed ? " Privileges updated." : ""));

        if (changed) {
            metadataIndexer.indexMetadata(String.valueOf(metadataId),
                DirectIndexSubmitter.INSTANCE, IndexingMode.full);
        }
    }

    /**
     * @return p, i or r from the first resource identifier matching the EEA pattern, or null.
     */
    private String getKind(AbstractMetadata metadata) throws Exception {
        MetadataSchema schema = schemaManager.getSchema(metadata.getDataInfo().getSchemaId());
        SavedQuery query = schema.getSchemaPlugin() == null
            ? null : schema.getSchemaPlugin().getSavedQuery(SAVED_QUERY);
        if (query == null) {
            return null;
        }

        Element xml = metadata.getXmlData(false);
        List<?> nodes = Xml.selectNodes(
            xml, query.getXpath(), schema.getNamespaces());
        for (Object node : nodes) {
            String value = node instanceof Text
                ? ((Text) node).getTextNormalize()
                : node instanceof Element ? ((Element) node).getTextNormalize() : String.valueOf(node);
            Matcher matcher = RESOURCE_ID_KIND.matcher(value);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }

    /**
     * Move all files of the record which are not yet in the target visibility.
     */
    private void setFilesVisibility(ServiceContext context, AbstractMetadata metadata,
                                    MetadataResourceVisibility target) {
        MetadataResourceVisibility source = target == MetadataResourceVisibility.PUBLIC
            ? MetadataResourceVisibility.PRIVATE
            : MetadataResourceVisibility.PUBLIC;
        if (context == null) {
            Log.warning(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: no service context, files of record %s not updated.",
                metadata.getUuid()));
            return;
        }
        boolean approved = !(metadata instanceof MetadataDraft);
        List<MetadataResource> files;
        try {
            files = store.getResources(context, metadata.getUuid(),
                source, null, approved);
        } catch (Exception e) {
            Log.error(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: can't list files of record %s. Error is: %s",
                metadata.getUuid(), e.getMessage()), e);
            return;
        }
        for (MetadataResource file : files) {
            try {
                store.patchResourceStatus(context, metadata.getUuid(), file.getFilename(),
                    target, approved);
                Log.info(Geonet.DATA_MANAGER, String.format(
                    "EEA resource access: file %s of record %s set to %s.",
                    file.getFilename(), metadata.getUuid(), target));
            } catch (Exception e) {
                Log.error(Geonet.DATA_MANAGER, String.format(
                    "EEA resource access: can't set file %s of record %s to %s. Error is: %s",
                    file.getFilename(), metadata.getUuid(), target, e.getMessage()), e);
            }
        }
    }

    /**
     * Save the record as XML in the record's files, named {title}_metadata_{uuid}.xml.
     * Previous copies (the title may have changed) are removed first.
     */
    private void saveMetadataXml(ServiceContext context, AbstractMetadata metadata,
                                 MetadataResourceVisibility visibility) {
        if (context == null) {
            Log.warning(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: no service context, XML of record %s not saved.",
                metadata.getUuid()));
            return;
        }
        String uuid = metadata.getUuid();
        boolean approved = !(metadata instanceof MetadataDraft);
        String suffix = String.format(METADATA_XML_SUFFIX_PATTERN, uuid);
        try {
            MetadataSchema schema = schemaManager.getSchema(metadata.getDataInfo().getSchemaId());
            String title = "";
            try {
                title = schema.queryString(TITLE_SAVED_QUERY, metadata.getXmlData(false));
            } catch (Exception e) {
                Log.warning(Geonet.DATA_MANAGER, String.format(
                    "EEA resource access: no title for record %s, saving XML without title. Error is: %s",
                    uuid, e.getMessage()));
            }
            String filename = sanitizeAndTrimTitle(title, uuid);

            for (MetadataResource file : store.getResources(context, uuid,
                org.fao.geonet.api.records.attachments.Sort.name, null, approved)) {
                if (file.getFilename().endsWith(suffix)) {
                    store.delResource(context, uuid, file.getVisibility(), file.getFilename(), approved);
                }
            }

            Element xml = removeWithheldElements(metadata, schema);
            try (java.io.InputStream is = new java.io.ByteArrayInputStream(
                Xml.getString(xml).getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                store.putResource(context, uuid, filename, is, new java.util.Date(),
                    visibility, approved);
            }
            Log.info(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: record %s saved as %s (%s).", uuid, filename, visibility));
        } catch (Exception e) {
            Log.error(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: can't save XML of record %s. Error is: %s",
                uuid, e.getMessage()), e);
        }
    }

    /**
     * The record without any withheld element: every operation filter of the schema
     * (editing, download, dynamic, authenticated, group owner...) is applied,
     * whatever the privileges of the readers of the file.
     */
    private Element removeWithheldElements(AbstractMetadata metadata, MetadataSchema schema)
        throws Exception {
        Element xml = metadata.getXmlData(false);
        List<Namespace> namespaces = schema.getNamespaces();
        List<String> filters = new ArrayList<>();
        Arrays.stream(ReservedOperation.values()).map(Enum::name).forEach(filters::add);
        Arrays.stream(MetadataOperationFilterType.values()).map(Enum::name).forEach(filters::add);
        for (String filter : filters) {
            XmlSerializer.removeFilteredElement(xml, schema.getOperationFilter(filter), namespaces);
        }
        return xml;
    }

    /**
     * File name from the title, without accents and special characters,
     * suffixed by _metadata_{uuid}.xml, at most 120 characters.
     */
    static String sanitizeAndTrimTitle(String title, String uuid) {
        String normalizedTitle = java.text.Normalizer.normalize(
            StringUtils.defaultString(title), java.text.Normalizer.Form.NFD);
        String titleWithoutAccents = normalizedTitle.replaceAll("\\p{InCombiningDiacriticalMarks}+", "");

        String sanitizedTitle = titleWithoutAccents
            .replaceAll("[^a-zA-Z0-9\\-]", "_")
            .replaceAll("_+", "_");

        String suffix = String.format(METADATA_XML_SUFFIX_PATTERN,
            StringUtils.defaultString(uuid).replaceAll("[^a-zA-Z0-9\\-]", "_"));
        int maxTitleLength = Math.max(0, 120 - suffix.length());
        if (sanitizedTitle.length() > maxTitleLength) {
            sanitizedTitle = sanitizedTitle.substring(0, maxTitleLength);
        }
        return sanitizedTitle + suffix;
    }

    private boolean hasOperation(int metadataId, int groupId, int operationId) {
        return operationAllowedRepository.existsById(new OperationAllowedId()
            .setMetadataId(metadataId).setGroupId(groupId).setOperationId(operationId));
    }

    private Set<Integer> getGroupIds(String names) {
        Set<Integer> ids = new LinkedHashSet<>();
        List<String> unknown = new ArrayList<>();
        for (String name : Arrays.stream(StringUtils.split(StringUtils.defaultString(names), ','))
            .map(String::trim).filter(StringUtils::isNotEmpty).collect(Collectors.toList())) {
            Group group = groupRepository.findByName(name);
            if (group == null) {
                unknown.add(name);
            } else {
                ids.add(group.getId());
            }
        }
        if (!unknown.isEmpty()) {
            Log.warning(Geonet.DATA_MANAGER, String.format(
                "EEA resource access: group(s) %s not found. Check eea.resourceaccess.groups.* in config.properties.",
                unknown));
        }
        return ids;
    }
}
