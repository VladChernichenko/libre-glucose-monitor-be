package che.glucosemonitorbe.coefficients;

/** Life cycle of a coefficient verification; at most one per user is RUNNING or AWAITING_DECISION. */
public enum Status { RUNNING, AWAITING_DECISION, CLOSED_KEPT, CLOSED_RESTORED, CANCELLED }
