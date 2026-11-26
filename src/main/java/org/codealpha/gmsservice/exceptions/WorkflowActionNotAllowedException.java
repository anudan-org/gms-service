package org.codealpha.gmsservice.exceptions;

/** A workflow action the user asked for is not allowed in the current state; the message is shown to the user. */
public class WorkflowActionNotAllowedException extends RuntimeException {
    public WorkflowActionNotAllowedException(String message) {
        super(message);
    }
}
