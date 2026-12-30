package com.ensure.proxy;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SemanticDemoTest {
    @Test void permissionAndPublicationAreIndependentOfTextAndClient() {
        String first = "/data/0/description";
        var viewer = SemanticDemo.resolve("a", "/demo/semantic", first);
        assertTrue(viewer.published() && viewer.fullAllowed());
        assertTrue(viewer.permissions().contains("education.read"));
        assertFalse(viewer.permissions().contains("education.full"));
        var draft = SemanticDemo.resolve("a", "/demo/semantic-restricted", first);
        assertTrue(draft.permissions().contains("education.read"));
        assertFalse(draft.published() || draft.fullAllowed());
        var denied = SemanticDemo.resolve("a", "/demo/semantic-denied", first);
        assertTrue(denied.published());
        assertFalse(denied.fullAllowed() || denied.permissions().contains("education.read"));
        assertFalse(SemanticDemo.resolve("a", "/demo/semantic", "/data/4/description").canReadRecord());
    }

    @Test void membershipIsBoundToOneTrustedProject() {
        for (int i = 0; i < 4; i++) {
            var grant = SemanticDemo.resolve("b", "/demo/semantic-member", "/data/" + i + "/description");
            assertEquals("cloud".equals(grant.projectId()), grant.projectMember());
        }
        var dual = SemanticDemo.resolve("b","/demo/dual","/data/content");
        assertFalse(dual.published() || dual.fullAllowed() || dual.projectMember());
    }
}
