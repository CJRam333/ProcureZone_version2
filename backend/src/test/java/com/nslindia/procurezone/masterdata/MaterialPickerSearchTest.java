package com.nslindia.procurezone.masterdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import com.nslindia.procurezone.mapping.CompanyPlantMaterialMapRepository;
import com.nslindia.procurezone.masterdata.dto.MaterialDropdownResponse;
import com.nslindia.procurezone.masterdata.service.MaterialSearchTerm;

/**
 * The material picker query (S1/S6 ranking, S8/S10/S12 duplicates, S11 company in the response, wildcard escaping)
 * run against a real database engine with the real entity mappings - not a mock - so the JPQL itself is exercised.
 * Hibernate builds the tables from the entities in an embedded H2, which keeps this independent of the (stale)
 * shared test schema.
 */
@DataJpaTest
@AutoConfigureTestDatabase
@TestPropertySource(properties = {
        "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false" })
class MaterialPickerSearchTest {

    @Autowired
    private CompanyPlantMaterialMapRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    private int mapId;

    @BeforeEach
    void data() {
        jdbc.update("DELETE FROM tbl_map_company_plant_material");
        jdbc.update("DELETE FROM tbl_material_master");
        jdbc.update("DELETE FROM tbl_company_master");
        jdbc.update("DELETE FROM tbl_plant_master");
        mapId = 0;

        company(1, "Nuziveedu Seeds");
        company(2, "Pravardhan Seeds");
        company(3, "Prabhat Agri");
        plant(1, "Plant A");
        plant(2, "Plant B");

        material(10, "AAA-KIT", "AAA-KIT", "Combo kit 100");                // description contains "kit"
        material(11, "ZZZ-1", "ZZZ-1", "Kit");                              // description EQUALS "kit"
        material(12, "ZZZ-2", "ZZZ-2", "Kit tray large");                   // description STARTS with "kit"
        material(13, "KIT-CODE-ONLY", "KIT-CODE-ONLY", "Plain tube");       // matches on CODE only
        material(14, "ZZZ-4", "Kit name only", "Plain rack");               // matches on NAME only
        material(15, "ZZZ-5", "ZZZ-5", "Master Mix Premium");               // under three companies
        material(16, "PCT-1", "PCT-1", "Buffer 50% solution");              // literal percent
        material(17, "PCT-2", "PCT-2", "Buffer 50X solution");              // a "%" wildcard would wrongly match it
        material(18, "UND_1", "UND_1", "Tube A_B");                         // literal underscore
        material(19, "UND_2", "UND_2", "Tube AXB");                         // an "_" wildcard would wrongly match it
        material(20, "NOMAP", "NOMAP", "Unmapped kit item");                // no stock rows at all

        // 10: the S8/S10/S12 shape - the same company stocked in TWO plants, plus a second company
        stock(1, 10, 1, "4.00");
        stock(1, 10, 2, "1.50");
        stock(2, 10, 1, "5.00");
        inactiveStock(3, 10, 2, "99.00");          // an inactive row must neither add a company nor add stock
        stock(1, 11, 1, "2");
        stock(1, 12, 1, "2");
        stock(1, 13, 1, "2");
        stock(1, 14, 1, "2");
        stock(1, 15, 1, "7");                       // Master Mix under three companies
        stock(2, 15, 1, "8");
        stock(3, 15, 2, "9");
        stock(1, 16, 1, "1");
        stock(1, 17, 1, "1");
        stock(1, 18, 1, "1");
        stock(1, 19, 1, "1");
    }

    // ---- S1/S6 ranking -------------------------------------------------------------------------------

    @Test
    void rankingIsDescriptionFirstThenCode_thenAlphabetical() {
        List<Integer> order = materialOrder(repository.searchForPicker("kit"));
        // 11 description equals "kit"; 12 description starts with it; 10 and 20 description contains it;
        // 13 matches on code only; 14 matches on name only. Within a tier: alphabetical by description.
        assertEquals(List.of(11, 12, 10, 20, 13, 14), order);
    }

    @Test
    void descriptionHitsAlwaysOutrankCodeHits() {
        List<Integer> order = materialOrder(repository.searchForPicker("kit"));
        assertTrue(order.indexOf(10) < order.indexOf(13), "a description match beats a code-only match");
        assertTrue(order.indexOf(11) < order.indexOf(10), "exact description beats contains");
    }

    @Test
    void theSearchIsCaseInsensitiveAndTrimmed() {
        assertEquals(materialOrder(repository.searchForPicker("kit")),
                materialOrder(repository.searchForPicker("  KiT  ")));
    }

    @Test
    void emptyTermReturnsEveryActiveMaterialAlphabeticallyByDescription() {
        List<MaterialDropdownResponse> rows = repository.searchForPicker("");
        assertEquals(11, new HashSet<>(materialOrder(rows)).size(), "all 11 active materials, unmapped ones included");
        List<String> descs = rows.stream().map(r -> r.materialDescription().toLowerCase()).toList();
        assertEquals(descs.stream().sorted().toList(), descs, "alphabetical by description");
    }

    // ---- S8/S10/S12 duplicates + S11 company --------------------------------------------------------

    @Test
    void aCompanyStockedInTwoPlantsAppearsOnce_withTheSummedStock() {
        List<MaterialDropdownResponse> rows = repository.searchForPicker("combo");
        assertEquals(2, rows.size(), "company 1 (two plants) + company 2 -> two rows, not three");
        MaterialDropdownResponse c1 = rows.stream().filter(r -> r.companyId() == 1).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("5.50").compareTo(c1.stockQuantity()), "4.00 + 1.50 over both plants");
        MaterialDropdownResponse c2 = rows.stream().filter(r -> r.companyId() == 2).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("5.00").compareTo(c2.stockQuantity()));
    }

    @Test
    void inactiveStockRowsAreNotCounted_andNeverAddACompanyRow() {
        List<MaterialDropdownResponse> rows = repository.searchForPicker("combo");
        assertTrue(rows.stream().noneMatch(r -> r.companyId() != null && r.companyId() == 3),
                "company 3's only mapping for this material is inactive");
    }

    @Test
    void noMaterialCompanyPairEverRepeats_forAnyTerm() {
        for (String term : new String[] { "", "kit", "combo", "mix", "tube", "a", "%", "_" }) {
            Set<String> pairs = new HashSet<>();
            for (MaterialDropdownResponse r : repository.searchForPicker(term)) {
                assertTrue(pairs.add(r.materialId() + "/" + r.companyId()),
                        "duplicate material+company for term '" + term + "': " + r.materialId() + "/" + r.companyId());
            }
        }
    }

    @Test
    void aMaterialUnderSeveralCompaniesGivesOneRowPerCompany_andEveryRowCarriesTheCompany() {
        List<MaterialDropdownResponse> rows = repository.searchForPicker("master mix");
        assertEquals(3, rows.size());
        Set<String> names = new HashSet<>();
        for (MaterialDropdownResponse r : rows) {
            assertEquals(15, r.materialId());
            assertTrue(r.companyId() != null && r.companyName() != null && !r.companyName().isBlank(),
                    "company id and name are in every row");
            names.add(r.companyName());
        }
        assertEquals(Set.of("Nuziveedu Seeds", "Pravardhan Seeds", "Prabhat Agri"), names);
    }

    @Test
    void theCompanyIsInTheJsonShapeTheFormsRead() throws Exception {
        MaterialDropdownResponse r = repository.searchForPicker("master mix").get(0);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(r);
        assertTrue(json.contains("\"companyId\":") && json.contains("\"companyName\":\""), json);
        assertNull(r.plantId(), "the picker has no single plant");
        assertNull(r.plantName());
    }

    @Test
    void anUnmappedMaterialStillAppears_withNoCompanyAndZeroStock() {
        List<MaterialDropdownResponse> rows = repository.searchForPicker("unmapped");
        assertEquals(1, rows.size());
        assertNull(rows.get(0).companyId());
        assertEquals(0, BigDecimal.ZERO.compareTo(rows.get(0).stockQuantity()));
    }

    // ---- the Inventory stock view keeps its per-plant rows ----------------------------------------------

    @Test
    void theInventoryStockViewStillListsOneRowPerCompanyAndPlant() {
        List<MaterialDropdownResponse> rows = repository.searchForStockView("combo");
        assertEquals(3, rows.size(), "company 1/plant 1, company 1/plant 2, company 2/plant 1");
        assertTrue(rows.stream().allMatch(r -> r.plantId() != null && r.plantName() != null));
    }

    @Test
    void theStockViewIsRankedTheSameWay() {
        assertEquals(List.of(11, 12, 10, 20, 13, 14), materialOrder(repository.searchForStockView("kit")));
    }

    // ---- wildcard escaping ----------------------------------------------------------------------------

    @Test
    void aTypedPercentSignIsLiteral() {
        assertEquals(List.of(16), materialOrder(repository.searchForPicker("50%")), "'50%' must not match '50X'");
    }

    @Test
    void aTypedUnderscoreIsLiteral() {
        assertEquals(List.of(18), materialOrder(repository.searchForPicker("a_b")), "'a_b' must not match 'AXB'");
    }

    @Test
    void aLoneWildcardCharacterMatchesOnlyRowsThatContainIt() {
        assertEquals(List.of(16), materialOrder(repository.searchForPicker("%")));
        assertEquals(List.of(18, 19), materialOrder(repository.searchForPicker("_")).stream().sorted().toList(),
                "only rows that really contain an underscore (codes UND_1/UND_2, description 'A_B')");
    }

    @Test
    void theEscapeCharacterItselfIsLiteral() {
        assertEquals("a!!b", MaterialSearchTerm.escapeLike("a!b"));
        assertTrue(repository.searchForPicker("!").isEmpty(), "no description/code contains '!'");
    }

    // ---- term preparation ------------------------------------------------------------------------------

    @Test
    void termPreparationEscapesAndBuildsPatterns() {
        MaterialSearchTerm t = MaterialSearchTerm.of("  50%_Kit ");
        assertEquals("50%_kit", t.search());
        assertEquals("50!%!_kit%", t.starts());
        assertEquals("%50!%!_kit%", t.contains());
        assertFalse(MaterialSearchTerm.of(null).search().length() > 0);
        assertTrue(MaterialSearchTerm.of("   ").isEmpty());
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private static List<Integer> materialOrder(List<MaterialDropdownResponse> rows) {
        return rows.stream().map(MaterialDropdownResponse::materialId).distinct().toList();
    }

    private void company(int id, String name) {
        jdbc.update("INSERT INTO tbl_company_master (comp_id, comp_code, comp_name, comp_status, comp_lmd, comp_lmu) VALUES (?,?,?,1,CURRENT_DATE,1)",
                id, "C" + id, name);
    }

    private void plant(int id, String name) {
        jdbc.update("INSERT INTO tbl_plant_master (plant_id, plant_code, plant_name, plant_status, plant_lmd, plant_lmu) VALUES (?,?,?,1,CURRENT_DATE,1)",
                id, "P" + id, name);
    }

    private void material(int id, String code, String name, String desc) {
        jdbc.update("INSERT INTO tbl_material_master (material_id, material_code, material_name, material_desc, "
                + "material_status, material_lmu, material_lmd) VALUES (?,?,?,?,1,1,CURRENT_DATE)", id, code, name, desc);
    }

    private void stock(int companyId, int materialId, int plantId, String qty) {
        map(companyId, materialId, plantId, 1, qty);
    }

    private void inactiveStock(int companyId, int materialId, int plantId, String qty) {
        map(companyId, materialId, plantId, 2, qty);
    }

    private void map(int companyId, int materialId, int plantId, int status, String qty) {
        jdbc.update("INSERT INTO tbl_map_company_plant_material (map_id, map_comp, map_plant, map_material, "
                + "map_quantity_stores, map_status, map_lmu, map_lmd) VALUES (?,?,?,?,?,?,1,CURRENT_DATE)",
                ++mapId, companyId, plantId, materialId, new BigDecimal(qty), status);
    }
}
