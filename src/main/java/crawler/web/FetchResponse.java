package crawler.web;

import java.util.List;

/**
 * A successfully downloaded page.
 *
 * @param url    the URL that was requested
 * @param status HTTP-like status code (always 200 for a success)
 * @param links  links exactly as written on the page: may be relative ("./5"), have
 *               fragments ("#top"), upper-case hosts, ":80" ports, and so on
 */
public record FetchResponse(String url, int status, List<String> links) {
    public FetchResponse {
        links = List.copyOf(links);
    }
}
