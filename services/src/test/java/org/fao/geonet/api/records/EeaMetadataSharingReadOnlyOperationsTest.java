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
package org.fao.geonet.api.records;

import org.fao.geonet.domain.Group;
import org.fao.geonet.domain.ReservedOperation;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;

/**
 * EEA / Read-only operations in the privileges panel.
 *
 * <p>EIONET, EEA_STAFF and EEA_RESTRICTED are only used to allow download (taskman #308677):
 * nobody creates or edits records in them, so their whole
 * row is read-only. Download for them is set by EeaResourceAccessListener from the resource identifier.
 *
 * <p>Unit test of the private helper, no Spring context or Elasticsearch needed.
 */
public class EeaMetadataSharingReadOnlyOperationsTest {

    private static final List<String> ALL_OPERATIONS = Arrays.stream(ReservedOperation.values())
        .map(Enum::name).collect(Collectors.toList());

    private MetadataSharingApi api;

    @Before
    public void setUp() {
        api = new MetadataSharingApi();
        ReflectionTestUtils.setField(api, "eeaInternalGroupNames", "EIONET, EEA_STAFF");
        ReflectionTestUtils.setField(api, "eeaRestrictedGroupNames", "EEA_RESTRICTED");
    }

    @Test
    public void wholeRowIsReadOnlyForInternalGroups() {
        assertEquals(ALL_OPERATIONS, readOnly("EIONET"));
        assertEquals(ALL_OPERATIONS, readOnly("EEA_STAFF"));
    }

    @Test
    public void wholeRowIsReadOnlyForRestrictedGroup() {
        assertEquals(ALL_OPERATIONS, readOnly("EEA_RESTRICTED"));
    }

    @Test
    public void otherGroupsAreEditable() {
        assertEquals(Collections.emptyList(), readOnly("SDI_DRAFT"));
        assertEquals(Collections.emptyList(), readOnly("all"));
        assertEquals(Collections.emptyList(), readOnly("SDI_INTERNAL"));
        assertEquals(Collections.emptyList(), readOnly("SDI_EDITING_DEFAULT"));
    }

    @Test
    public void unsetPropertiesLockNothing() {
        ReflectionTestUtils.setField(api, "eeaInternalGroupNames", null);
        ReflectionTestUtils.setField(api, "eeaRestrictedGroupNames", null);
        assertEquals(Collections.emptyList(), readOnly("EIONET"));
    }

    @SuppressWarnings("unchecked")
    private List<String> readOnly(String groupName) {
        Group group = new Group().setName(groupName);
        return (List<String>) ReflectionTestUtils.invokeMethod(api, "getReadOnlyOperations", group);
    }
}
