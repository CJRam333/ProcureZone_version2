package com.nslindia.procurezone.notification.repository;

import com.nslindia.procurezone.notification.model.EmailLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface EmailLogRepository extends JpaRepository<EmailLog, Long> {

    /**
     * Find emails by status
     */
    List<EmailLog> findByStatus(String status);

    /**
     * Find failed emails for retry
     */
    @Query("SELECT e FROM EmailLog e WHERE e.status = 'FAILED' AND e.retryCount < 3")
    List<EmailLog> findFailedEmailsForRetry();

    /**
     * Find emails sent in date range
     */
    List<EmailLog> findBySentDateBetween(LocalDateTime startDate, LocalDateTime endDate);

    /**
     * Find emails by template code
     */
    Page<EmailLog> findByTemplateCode(String templateCode, Pageable pageable);

    /**
     * Count emails by status
     */
    Long countByStatus(String status);

    /**
     * Mail-health canary: rows in [from, to) grouped by template and status, as {templateCode, status, count}.
     * Read-only; added for the daily canary, no other caller.
     */
    @Query("SELECT e.templateCode, e.status, COUNT(e) FROM EmailLog e "
            + "WHERE e.sentDate >= :from AND e.sentDate < :to GROUP BY e.templateCode, e.status ORDER BY e.templateCode")
    List<Object[]> countByTemplateAndStatus(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
