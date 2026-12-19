package secreate.emulator;

/** Отказ, у которого есть код в контракте. */
final class ProblemException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;

    ProblemException(int status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static ProblemException malformed(String detail) {
        return new ProblemException(400, "MALFORMED_REQUEST", detail);
    }

    Problem toProblem() {
        return new Problem(status, code, getMessage());
    }
}
