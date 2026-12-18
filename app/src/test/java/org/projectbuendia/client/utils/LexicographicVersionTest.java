// Copyright 2026 The Project Buendia Authors
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not
// use this file except in compliance with the License.  You may obtain a copy
// of the License at: http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software distrib-
// uted under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES
// OR CONDITIONS OF ANY KIND, either express or implied.  See the License for
// specific language governing permissions and limitations under the License.

package org.projectbuendia.client.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** The in-app updater offers and installs updates by these comparisons. */
public class LexicographicVersionTest {

    private static LexicographicVersion v(String raw) {
        return LexicographicVersion.parse(raw);
    }

    @Test public void comparesComponentsAsNumbers() {
        assertTrue(v("1.7.2").greaterThan(v("1.7.1")));
        assertTrue(v("1.7.10").greaterThan(v("1.7.9")));
        assertTrue(v("2.0.0").greaterThan(v("1.70.0")));
        assertFalse(v("1.7.1").greaterThan(v("1.7.1")));
    }

    @Test public void aLongerVersionWithTheSamePrefixIsGreater() {
        assertTrue(v("1.7.0").greaterThan(v("1.7")));
        assertTrue(v("1.7").lessThan(v("1.7.0")));
    }

    @Test public void equalVersionsAreEqualAndHashAlike() {
        assertEquals(v("1.7.2"), v("1.7.2"));
        assertEquals(v("1.7.2").hashCode(), v("1.7.2").hashCode());
        assertNotEquals(v("1.7.2"), v("1.7.3"));
    }

    @Test(expected = IllegalArgumentException.class) public void rejectsADevName() {
        v("dev");
    }

    @Test(expected = IllegalArgumentException.class) public void rejectsASuffix() {
        v("1.7-rc");
    }
}
