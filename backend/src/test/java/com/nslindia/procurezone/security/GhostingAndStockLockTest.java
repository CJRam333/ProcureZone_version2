package com.nslindia.procurezone.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Package C items 2 and 3, as regression guards that scan EVERY controller (so a future endpoint cannot
 * quietly bring the ghosted role or an open stock write back). Reflection only: no Spring context.
 */
class GhostingAndStockLockTest {

    private static List<Class<?>> controllers() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition d) {
                return true;
            }
        };
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<Class<?>> out = new ArrayList<>();
        for (var bd : scan.findCandidateComponents("com.nslindia.procurezone")) {
            out.add(Class.forName(bd.getBeanClassName()));
        }
        return out;
    }

    private static Method method(Class<?> c, String name) {
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new AssertionError("no method " + name + " on " + c.getSimpleName());
    }

    private static String pre(Method m) {
        PreAuthorize p = m.getAnnotation(PreAuthorize.class);
        return p == null ? null : p.value();
    }

    private static boolean isEndpoint(Method m) {
        return m.isAnnotationPresent(GetMapping.class) || m.isAnnotationPresent(PostMapping.class)
                || m.isAnnotationPresent(PutMapping.class) || m.isAnnotationPresent(DeleteMapping.class)
                || m.isAnnotationPresent(PatchMapping.class);
    }

    @Test
    void noControllerRoleCheckMentionsPlantManagerAnyMore() throws Exception {
        List<String> offenders = new ArrayList<>();
        for (Class<?> c : controllers()) {
            PreAuthorize cls = c.getAnnotation(PreAuthorize.class);
            if (cls != null && cls.value().contains("PLANTMANAGER")) {
                offenders.add(c.getSimpleName() + " (class)");
            }
            for (Method m : c.getDeclaredMethods()) {
                String v = pre(m);
                if (v != null && v.contains("PLANTMANAGER")) {
                    offenders.add(c.getSimpleName() + "." + m.getName());
                }
            }
        }
        assertTrue(offenders.isEmpty(), "PLANTMANAGER still in role checks: " + offenders);
    }

    @Test
    void theWholePlantIndentModuleAnswers403() throws Exception {
        Class<?> c = Class.forName("com.nslindia.procurezone.plantindent.PlantIndentController");
        assertEquals("denyAll()", c.getAnnotation(PreAuthorize.class).value());
        int endpoints = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!isEndpoint(m)) {
                continue;
            }
            endpoints++;
            String v = pre(m);
            assertTrue(v == null || v.equals("denyAll()"), m.getName() + " must not be open: " + v);
        }
        assertTrue(endpoints > 20, "expected the whole controller to be scanned, found " + endpoints);
    }

    @Test
    void plantMasterWritesAreClosedButReadsStayOpenForTheCoreForms() throws Exception {
        Class<?> c = Class.forName("com.nslindia.procurezone.masterdata.controller.PlantController");
        for (Method m : c.getDeclaredMethods()) {
            if (m.isAnnotationPresent(PostMapping.class) || m.isAnnotationPresent(PutMapping.class)
                    || m.isAnnotationPresent(DeleteMapping.class)) {
                assertEquals("denyAll()", pre(m), m.getName());
            }
            if (m.isAnnotationPresent(GetMapping.class)) {
                assertEquals("isAuthenticated()", pre(m), m.getName());   // GET /plants/active feeds the indent form
            }
        }
    }

    @Test
    void indentHoldAndResumeAreGhosted() throws Exception {
        Class<?> c = Class.forName("com.nslindia.procurezone.indent.IndentController");
        assertEquals("denyAll()", pre(method(c, "holdIndent")));
        assertEquals("denyAll()", pre(method(c, "resumeIndent")));
        // complete is deliberately NOT changed in this package
        assertFalse("denyAll()".equals(pre(method(c, "completeIndent"))));
    }

    @Test
    void stockWritesThroughPlantMaterialsAreLocked() throws Exception {
        Class<?> c = Class.forName("com.nslindia.procurezone.mapping.CompanyPlantMaterialController");
        for (String name : new String[] { "createMapping", "updateMapping", "deactivateMapping" }) {
            assertEquals("denyAll()", pre(method(c, name)), name);
        }
        // reads are untouched
        assertFalse("denyAll()".equals(pre(method(c, "getAllMappings"))));
    }

    @Test
    void manualStockAdjustmentIsLocked() throws Exception {
        Class<?> c = Class.forName("com.nslindia.procurezone.inventory.InventoryController");
        assertEquals("denyAll()", pre(method(c, "stockAdjustment")));
        // the read-only stock endpoints keep their role checks
        assertFalse("denyAll()".equals(pre(method(c, "getStockView"))));
        assertFalse("denyAll()".equals(pre(method(c, "getInventory"))));
    }

    @Test
    void companyLocationMaterialWritesAreLockedButReadsStay() throws Exception {
        Class<?> c = Class.forName("com.nslindia.procurezone.mapping.CompanyLocationMaterialController");
        int writes = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (m.isAnnotationPresent(PostMapping.class) || m.isAnnotationPresent(PutMapping.class)
                    || m.isAnnotationPresent(DeleteMapping.class)) {
                writes++;
                assertEquals("denyAll()", pre(m), m.getName());
            } else if (m.isAnnotationPresent(GetMapping.class)) {
                assertFalse("denyAll()".equals(pre(m)), m.getName() + " (read) must stay open");
            }
        }
        assertEquals(3, writes, "POST, PUT, DELETE");
    }

    @Test
    void everyStockWriteEndpointIsLockedAcrossAllControllers() throws Exception {
        // Guard: any NEW controller write whose path mentions stock/inventory/material quantity must be a conscious
        // decision. Known stock writers and their required state:
        java.util.Map<String, String> locked = java.util.Map.of(
                "CompanyPlantMaterialController", "createMapping,updateMapping,deactivateMapping",
                "CompanyLocationMaterialController", "createMapping,updateMapping,deactivateMapping",
                "InventoryController", "stockAdjustment");
        for (var e : locked.entrySet()) {
            Class<?> c = null;
            for (Class<?> k : controllers()) {
                if (k.getSimpleName().equals(e.getKey())) {
                    c = k;
                }
            }
            assertTrue(c != null, "controller not found: " + e.getKey());
            for (String name : e.getValue().split(",")) {
                assertEquals("denyAll()", pre(method(c, name)), e.getKey() + "." + name);
            }
        }
        // And the filter chain denies them too, whatever the body (method security runs after body validation).
        String security = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/nslindia/procurezone/config/SecurityConfig.java"));
        assertTrue(security.contains("HttpMethod.POST, \"/api/v1/inventory/adjustment\""), "adjustment");
        for (String verb : new String[] { "POST", "PUT", "DELETE" }) {
            assertTrue(security.contains("HttpMethod." + verb + ", \"/api/v1/company-location-materials/**\""), verb);
        }
    }
}
