package org.codealpha.gmsservice.repositories;

import jakarta.persistence.LockModeType;
import org.codealpha.gmsservice.entities.DisbursementPaymentRequest;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

import java.util.List;
import java.util.Optional;

public interface DisbursementPaymentRequestRepository extends CrudRepository<DisbursementPaymentRequest, Long> {

    List<DisbursementPaymentRequest> findByDisbursementIdOrderByCreatedAtDesc(Long disbursementId);

    Optional<DisbursementPaymentRequest> findFirstByDisbursementIdOrderByCreatedAtDesc(Long disbursementId);

    Optional<DisbursementPaymentRequest> findByRequestUid(String requestUid);

    /** Row lock so concurrent webhook deliveries for the same request are processed one at a time. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from disbursement_payment_requests p where p.requestUid = ?1")
    Optional<DisbursementPaymentRequest> findByRequestUidForUpdate(String requestUid);
}
