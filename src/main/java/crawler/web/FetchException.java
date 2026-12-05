package crawler.web;

/** A fetch that did not produce a page. */
public final class FetchException extends Exception {

    private static final long serialVersionUID = 1L;

    /** What went wrong. Only some kinds are worth retrying. */
    public enum Kind {
        /** The server did not answer in time. Retry: it may be fine next time. */
        TIMEOUT(true),
        /** HTTP 5xx: the server had a problem. Retry. */
        SERVER_ERROR(true),
        /** HTTP 404: the page does not exist. Retrying will not help. */
        NOT_FOUND(false),
        /** The URL itself is broken. Retrying will not help. */
        BAD_REQUEST(false),
        /** The fetching thread was interrupted. */
        INTERRUPTED(false);

        private final boolean retryable;

        Kind(boolean retryable) {
            this.retryable = retryable;
        }
    }

    private final Kind kind;
    private final String url;

    public FetchException(Kind kind, String url, String message) {
        super(kind + " " + url + (message == null ? "" : " (" + message + ")"));
        this.kind = kind;
        this.url = url;
    }

    public Kind kind() {
        return kind;
    }

    public String url() {
        return url;
    }

    /** True if trying the same URL again later might succeed. */
    public boolean retryable() {
        return kind.retryable;
    }
}
