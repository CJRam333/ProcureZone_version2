package com.nslindia.procurezone.mapping;

import com.nslindia.procurezone.masterdata.dto.MaterialDropdownResponse;
import com.nslindia.procurezone.masterdata.service.MaterialSearchTerm;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * Repository for Company-Plant-Material Mapping
 * 
 * @author NSL India
 * @version 1.0
 */
@Repository
public interface CompanyPlantMaterialMapRepository extends JpaRepository<CompanyPlantMaterialMap, Integer> {

        /**
         * Find mapping by company, plant, and material
         */
        @Query("SELECT cpm FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.company.id = :companyId " +
                        "AND cpm.plant.id = :plantId " +
                        "AND cpm.material.id = :materialId")
        Optional<CompanyPlantMaterialMap> findByCompanyAndPlantAndMaterial(
                        @Param("companyId") Integer companyId,
                        @Param("plantId") Integer plantId,
                        @Param("materialId") Integer materialId);

        /**
         * Duplicate-tolerant variant: returns ALL mappings for a company+plant+material rather than a
         * single result. The SAP import uses this so a pre-existing duplicate row set (same triple)
         * cannot throw NonUniqueResultException and roll back the whole batch.
         */
        @Query("SELECT cpm FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.company.id = :companyId " +
                        "AND cpm.plant.id = :plantId " +
                        "AND cpm.material.id = :materialId " +
                        "ORDER BY cpm.id ASC")
        List<CompanyPlantMaterialMap> findAllByCompanyAndPlantAndMaterial(
                        @Param("companyId") Integer companyId,
                        @Param("plantId") Integer plantId,
                        @Param("materialId") Integer materialId);

        /**
         * Find all active mappings for a plant
         */
        @Query("SELECT cpm FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.plant.id = :plantId " +
                        "AND cpm.status = 1")
        List<CompanyPlantMaterialMap> findActiveByPlant(@Param("plantId") Integer plantId);

        /**
         * Find all active mappings for a company
         */
        @Query("SELECT cpm FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.company.id = :companyId " +
                        "AND cpm.status = 1")
        List<CompanyPlantMaterialMap> findActiveByCompany(@Param("companyId") Integer companyId);

        /**
         * Find all materials available at a specific plant
         */
        @Query("SELECT cpm FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.company.id = :companyId " +
                        "AND cpm.plant.id = :plantId " +
                        "AND cpm.status = 1")
        List<CompanyPlantMaterialMap> findMaterialsByCompanyAndPlant(
                        @Param("companyId") Integer companyId,
                        @Param("plantId") Integer plantId);

        /**
         * Check if material is available at plant
         */
        @Query("SELECT CASE WHEN COUNT(cpm) > 0 THEN true ELSE false END " +
                        "FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.company.id = :companyId " +
                        "AND cpm.plant.id = :plantId " +
                        "AND cpm.material.id = :materialId " +
                        "AND cpm.status = 1")
        boolean isMaterialAvailableAtPlant(
                        @Param("companyId") Integer companyId,
                        @Param("plantId") Integer plantId,
                        @Param("materialId") Integer materialId);

        /**
         * Find materials for reorder
         */
        @Query("SELECT cpm FROM CompanyPlantMaterialMap cpm " +
                        "WHERE cpm.plant.id = :plantId " +
                        "AND cpm.status = 1 " +
                        "ORDER BY cpm.quantity ASC")
        List<CompanyPlantMaterialMap> findMaterialsForReorder(@Param("plantId") Integer plantId);

        @Query("SELECT SUM(s.quantity) FROM CompanyPlantMaterialMap s " +
                        "WHERE s.material.id = :materialId AND s.status IN (0, 1)")
        Optional<BigDecimal> sumQuantityByMaterial(@Param("materialId") Integer materialId);

        /**
         * Distinct company names stocking a material — the SAME source/filter the material dropdown
         * and Inventory use (tbl_map_company_plant_material, status IN (0,1)). This is the multi-company
         * list shown in the detail-page "Company" column. (Previously the column resolved from the
         * separate tbl_pz_map_company_plant_material via CompanyPlantMaterialRepository, which does not
         * match the dropdown's data — causing the empty/inconsistent Company column.)
         */
        @Query("SELECT DISTINCT co.name FROM CompanyPlantMaterialMap s JOIN s.company co " +
                        "WHERE s.material.id = :materialId AND s.status IN (0, 1) ORDER BY co.name")
        List<String> findCompanyNamesByMaterial(@Param("materialId") Integer materialId);

        // ------------------------------------------------------------------------------------------------
        // Material search (picker on the indent + issue-note forms) and Inventory stock view.
        //
        // Both read the SAME stock source and apply the SAME match rule (code OR name OR description
        // contains the term, LIKE wildcards escaped with '!'); they differ only in grouping:
        //   - picker       : ONE row per material + company (stock = sum over that company's plants).
        //                    Previously a company stocked in two plants appeared twice (join fan-out).
        //   - stock view   : one row per material + company + plant (the Inventory screen shows the plant).
        // Ranking is a CASE in ORDER BY only (it never changes which rows match):
        //   0 description equals the term, 1 description starts with it, 2 description contains it,
        //   3 matched on code, 4 anything else (matched on name) - then alphabetical by description.
        // Callers pass a MaterialSearchTerm's parts via the default methods below.
        // ------------------------------------------------------------------------------------------------

        @Query("""
                        SELECT new com.nslindia.procurezone.masterdata.dto.MaterialDropdownResponse(
                            m.id, m.code, m.name, m.description,
                            co.id, co.name,
                            COALESCE(SUM(s.quantity), 0))
                        FROM Material m
                        LEFT JOIN CompanyPlantMaterialMap s ON s.material = m AND s.status IN (0, 1)
                        LEFT JOIN s.company co
                        WHERE m.status = 1
                        AND (:search = ''
                             OR LOWER(m.code) LIKE :contains ESCAPE '!'
                             OR LOWER(m.name) LIKE :contains ESCAPE '!'
                             OR LOWER(m.description) LIKE :contains ESCAPE '!')
                        GROUP BY m.id, m.code, m.name, m.description, co.id, co.name
                        ORDER BY
                            CASE WHEN :search <> '' AND LOWER(m.description) = :search THEN 0
                                 WHEN :search <> '' AND LOWER(m.description) LIKE :starts ESCAPE '!' THEN 1
                                 WHEN :search <> '' AND LOWER(m.description) LIKE :contains ESCAPE '!' THEN 2
                                 WHEN :search <> '' AND LOWER(m.code) LIKE :contains ESCAPE '!' THEN 3
                                 ELSE 4 END,
                            LOWER(m.description), m.code, co.name
                        """)
        List<MaterialDropdownResponse> searchPickerRanked(
                        @Param("search") String search,
                        @Param("starts") String starts,
                        @Param("contains") String contains);

        @Query("""
                        SELECT new com.nslindia.procurezone.masterdata.dto.MaterialDropdownResponse(
                            m.id, m.code, m.name, m.description,
                            co.id, co.name, pl.id, pl.name,
                            COALESCE(SUM(s.quantity), 0))
                        FROM Material m
                        LEFT JOIN CompanyPlantMaterialMap s ON s.material = m AND s.status IN (0, 1)
                        LEFT JOIN s.company co
                        LEFT JOIN s.plant pl
                        WHERE m.status = 1
                        AND (:search = ''
                             OR LOWER(m.code) LIKE :contains ESCAPE '!'
                             OR LOWER(m.name) LIKE :contains ESCAPE '!'
                             OR LOWER(m.description) LIKE :contains ESCAPE '!')
                        GROUP BY m.id, m.code, m.name, m.description, co.id, co.name, pl.id, pl.name
                        ORDER BY
                            CASE WHEN :search <> '' AND LOWER(m.description) = :search THEN 0
                                 WHEN :search <> '' AND LOWER(m.description) LIKE :starts ESCAPE '!' THEN 1
                                 WHEN :search <> '' AND LOWER(m.description) LIKE :contains ESCAPE '!' THEN 2
                                 WHEN :search <> '' AND LOWER(m.code) LIKE :contains ESCAPE '!' THEN 3
                                 ELSE 4 END,
                            LOWER(m.description), m.code, co.name, pl.name
                        """)
        List<MaterialDropdownResponse> searchStockRowsRanked(
                        @Param("search") String search,
                        @Param("starts") String starts,
                        @Param("contains") String contains);

        /** Picker rows: one per material + company, ranked. See the block comment above. */
        default List<MaterialDropdownResponse> searchForPicker(String rawSearch) {
                MaterialSearchTerm t = MaterialSearchTerm.of(rawSearch);
                return searchPickerRanked(t.search(), t.starts(), t.contains());
        }

        /** Inventory stock-view rows: one per material + company + plant, ranked. */
        default List<MaterialDropdownResponse> searchForStockView(String rawSearch) {
                MaterialSearchTerm t = MaterialSearchTerm.of(rawSearch);
                return searchStockRowsRanked(t.search(), t.starts(), t.contains());
        }

        @Query("""
                        SELECT new com.nslindia.procurezone.masterdata.dto.MaterialDropdownResponse(
                            m.id, m.code, m.name, m.description,
                            co.id, co.name, pl.id, pl.name,
                            COALESCE(SUM(s.quantity), 0))
                        FROM Material m
                        LEFT JOIN CompanyPlantMaterialMap s ON s.material = m AND s.status IN (0, 1)
                        LEFT JOIN s.company co
                        LEFT JOIN s.plant pl
                        WHERE m.status = 1
                        AND (co.id IS NULL OR co.id IN :companyIds)
                        AND (:search = ''
                             OR LOWER(m.code) LIKE LOWER(CONCAT('%', :search, '%'))
                             OR LOWER(m.name) LIKE LOWER(CONCAT('%', :search, '%'))
                             OR LOWER(m.description) LIKE LOWER(CONCAT('%', :search, '%')))
                        GROUP BY m.id, m.code, m.name, m.description, co.id, co.name, pl.id, pl.name
                        ORDER BY m.code
                        """)
        List<MaterialDropdownResponse> searchForDropdownByCompanies(
                        @Param("search") String search,
                        @Param("companyIds") List<Integer> companyIds);
}
