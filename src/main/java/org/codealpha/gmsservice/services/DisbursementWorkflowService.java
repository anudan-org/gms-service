package org.codealpha.gmsservice.services;

import org.codealpha.gmsservice.constants.AppConfiguration;
import org.codealpha.gmsservice.entities.*;
import org.codealpha.gmsservice.exceptions.ApplicationException;
import org.joda.time.DateTime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Moves a disbursement from one workflow state to another: status, note, notifications/emails,
 * empty actual-disbursement row on approval and the history snapshot. Extracted from
 * DisbursementsController.moveDisbursementState so that the UI and the payment webhook share one
 * implementation of the workflow.
 */
@Service
public class DisbursementWorkflowService {

    public static final String CLOSED = "CLOSED";
    public static final String ACTIVE = "ACTIVE";
    public static final String DISBURSEMENT = "DISBURSEMENT";
    public static final String PLEASE_REVIEW = "Please review.";
    public static final String RELEASE_VERSION = "%RELEASE_VERSION%";
    public static final String TENANT = "%TENANT%";

    @Autowired
    private DisbursementService disbursementService;
    @Autowired
    private UserService userService;
    @Autowired
    private WorkflowStatusService workflowStatusService;
    @Autowired
    private WorkflowStatusTransitionService workflowStatusTransitionService;
    @Autowired
    private DisbursementSnapshotService disbursementSnapshotService;
    @Autowired
    private AppConfigService appConfigService;
    @Autowired
    private CommonEmailService commonEmailService;
    @Autowired
    private NotificationsService notificationsService;
    @Autowired
    private ReleaseService releaseService;
    @Autowired
    private PaymentIntegrationService paymentIntegrationService;

    /**
     * Moves the disbursement to {@code toStateId}. {@code fromStateId} is the state the caller saw;
     * like the legacy endpoint, the current assignment is resolved from the disbursement's actual
     * status. Returns the saved disbursement without the UI view data (see
     * DisbursementService.disbursementToReturn).
     */
    @Transactional
    public Disbursement move(Long disbursementId, Long fromStateId, Long toStateId, Long actorUserId, String note) {
        Disbursement disbursement = disbursementService.getDisbursementById(disbursementId);
        final Disbursement finalDisbursement = disbursement;
        WorkflowStatus previousState = disbursement.getStatus();

        DisbursementAssignment currentAssignment = disbursementService.getDisbursementAssignments(disbursement)
                .stream()
                .filter(ass -> ass.getDisbursementId().longValue() == disbursementId.longValue()
                        && ass.getStateId().longValue() == finalDisbursement.getStatus().getId().longValue())
                .findFirst()
                .orElseThrow(() -> new ApplicationException("No workflow assignment found for disbursement "
                        + disbursementId + " in state " + finalDisbursement.getStatus().getId()));
        User previousOwner = userService.getUserById(currentAssignment.getOwner());

        boolean hasNote = note != null && !note.trim().equalsIgnoreCase("");
        User actor = userService.getUserById(actorUserId);
        WorkflowStatus toStatus = workflowStatusService.findById(toStateId);
        paymentIntegrationService.checkCanLeaveActive(disbursement, toStatus);

        disbursement.setStatus(toStatus);
        disbursement.setNote(hasNote ? note : "No note added");
        disbursement.setNoteAdded(new Date());
        disbursement.setNoteAddedBy(actor.getId());

        Date currentDateTime = DateTime.now().withSecondOfMinute(0).withMillisOfSecond(0).toDate();
        disbursement.setUpdatedAt(currentDateTime);
        disbursement.setUpdatedBy(actor.getEmailId());
        disbursement.setMovedOn(currentDateTime);
        disbursement = disbursementService.saveDisbursement(disbursement);

        List<User> usersToNotify = new ArrayList<>();
        List<DisbursementAssignment> assigments = disbursementService.getDisbursementAssignments(disbursement);
        assigments.forEach(ass -> {
            if (ass.getOwner() == null || ass.getOwner() == 0) {
                return;
            }
            User owner = userService.getUserById(ass.getOwner());
            if (owner == null) {
                return;
            }
            if (usersToNotify.stream().noneMatch(u -> u.getId().longValue() == owner.getId().longValue())) {
                usersToNotify.add(owner);
            }
        });

        Optional<DisbursementAssignment> disbAss = assigments.stream()
                .filter(ass -> ass.getDisbursementId().longValue() == disbursementId.longValue()
                        && ass.getStateId().longValue() == toStateId.longValue())
                .findAny();
        User currentOwner = new User();
        if (disbAss.isPresent()) {
            currentOwner = userService.getUserById(disbAss.get().getOwner());
        }

        WorkflowStatusTransition transition = workflowStatusTransitionService
                .findByFromAndToStates(previousState, toStatus);

        Long granterOrgId = finalDisbursement.getGrant().getGrantorOrganization().getId();
        // Email and in-app notification share the same content (legacy built it twice with identical arguments).
        String[] notificationContent = disbursementService.buildEmailNotificationContent(finalDisbursement,
                actor,
                appConfigService.getAppConfigForGranterOrg(granterOrgId,
                        AppConfiguration.DISBURSEMENT_STATE_CHANGED_MAIL_SUBJECT).getConfigValue(),
                appConfigService.getAppConfigForGranterOrg(granterOrgId,
                        AppConfiguration.DISBURSEMENT_STATE_CHANGED_MAIL_MESSAGE).getConfigValue(),
                toStatus.getName(),
                currentOwner == null ? "-"
                        : (currentOwner.getFirstName().concat(" ").concat(currentOwner.getLastName())),
                previousState.getName(),
                previousOwner == null ? " -"
                        : previousOwner.getFirstName().concat(" ").concat(previousOwner.getLastName()),
                transition == null ? "Request Modifications" : transition.getAction(), "Yes", PLEASE_REVIEW,
                hasNote ? "Yes" : "No",
                hasNote ? PLEASE_REVIEW : "",
                "", null, null, null, null);
        String[] footer = new String[] { appConfigService
                .getAppConfigForGranterOrg(granterOrgId, AppConfiguration.PLATFORM_EMAIL_FOOTER)
                .getConfigValue()
                .replace(RELEASE_VERSION, releaseService.getCurrentRelease().getVersion())
                .replace(TENANT, finalDisbursement.getGrant().getGrantorOrganization().getName()) };

        // Moving to CLOSED notifies the owner of the state being left; any other move notifies the new owner.
        User primaryRecipient;
        if (!toStatus.getInternalStatus().equalsIgnoreCase(CLOSED)) {
            primaryRecipient = currentOwner;
        } else {
            WorkflowStatus activeStatus = workflowStatusService.findById(fromStateId);
            Optional<DisbursementAssignment> first = assigments.stream()
                    .filter(ass -> ass.getStateId().longValue() == activeStatus.getId().longValue())
                    .findFirst();
            primaryRecipient = userService.getUserById(first.isPresent() ? first.get().getOwner() : null);
        }
        final User recipient = primaryRecipient;
        usersToNotify.removeIf(u -> (recipient != null && u.getId().longValue() == recipient.getId().longValue())
                || u.isDeleted());

        commonEmailService.sendMail(
                new String[] { (recipient != null && !recipient.isDeleted()) ? recipient.getEmailId() : null },
                usersToNotify.stream().map(User::getEmailId).collect(Collectors.toList())
                        .toArray(new String[usersToNotify.size()]),
                notificationContent[0], notificationContent[1], footer);
        usersToNotify.forEach(u -> notificationsService.saveNotification(notificationContent,
                u.getId(), finalDisbursement.getId(), DISBURSEMENT));
        notificationsService.saveNotification(notificationContent, recipient != null ? recipient.getId() : 0L,
                finalDisbursement.getId(), DISBURSEMENT);

        if (toStatus.getInternalStatus().equalsIgnoreCase(ACTIVE)) {
            disbursementService.createEmtptyActualDisbursement(disbursement);
        }
        paymentIntegrationService.onDisbursementMoved(disbursement, previousState.getInternalStatus(), toStatus,
                actorUserId);

        saveSnapShot(disbursement, fromStateId, toStateId, currentOwner, previousOwner);

        return disbursement;
    }

    /**
     * Records the disbursement as done after an external payment: follows the approved (ACTIVE) state's
     * configured transition into the CLOSED state, exactly as the "Record Disbursement" action does.
     */
    @Transactional
    public Disbursement closeAfterPayment(Long disbursementId, Long actorUserId, String note) {
        Disbursement disbursement = disbursementService.getDisbursementById(disbursementId);
        WorkflowStatus current = disbursement.getStatus();
        if (!ACTIVE.equalsIgnoreCase(current.getInternalStatus())) {
            throw new ApplicationException("Disbursement " + disbursementId + " is not awaiting recording");
        }
        WorkflowStatus closedState = workflowStatusTransitionService.getByFromStatus(current).stream()
                .map(WorkflowStatusTransition::getToState)
                .filter(to -> CLOSED.equalsIgnoreCase(to.getInternalStatus()))
                .findFirst()
                .orElseThrow(() -> new ApplicationException("No transition to a closed state from " + current.getName()));
        return move(disbursementId, current.getId(), closedState.getId(), actorUserId, note);
    }

    private void saveSnapShot(Disbursement disbursement, Long fromStateId, Long toStateId, User currentUser,
                              User previousUser) {

        DisbursementSnapshot snapshot = new DisbursementSnapshot();
        snapshot.setStatusId(fromStateId);
        snapshot.setDisbursementId(disbursement.getId());
        snapshot.setReason(disbursement.getReason());
        snapshot.setRequestedAmount(disbursement.getRequestedAmount());
        snapshot.setFromNote(disbursement.getNote());
        snapshot.setFromStateId(fromStateId);
        snapshot.setToStateId(toStateId);
        snapshot.setAssignedToId(currentUser == null ? null : currentUser.getId());
        snapshot.setMovedBy(previousUser == null ? null : previousUser.getId());
        snapshot.setMovedOn(disbursement.getMovedOn());

        disbursementSnapshotService.saveSnapShot(snapshot);
    }
}
