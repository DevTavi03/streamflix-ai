package com.recopeli.entregable.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recopeli.entregable.dto.TmdbDetailsDto;
import com.recopeli.entregable.model.Movie;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class TmdbService {
    private static final Logger log = LoggerFactory.getLogger(TmdbService.class);
    private static final String IMAGE_BASE = "https://image.tmdb.org/t/p/";
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\s*\\(\\d{4}\\)\\s*$");
    private static final Pattern AKA_PATTERN = Pattern.compile("(?i)\\s+(?:a\\.?k\\.?a\\.?|aka)\\s+.*$");
    private static final Pattern PARENTHESES_PATTERN = Pattern.compile("\\s*\\([^)]*\\)");
    private static final Pattern TRAILING_ARTICLE_PATTERN = Pattern.compile("(?i)^(.+?),\\s*(the|a|an)$");
    private static final long MIN_EXTERNAL_CALL_INTERVAL_MS = 120;
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final DataLoaderService data;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ConcurrentHashMap<Integer, TmdbDetailsDto> cache = new ConcurrentHashMap<>();
    private long lastExternalCallAt;

    @Value("${tmdb.api.key:}")
    private String tmdbApiKey;

    public TmdbService(DataLoaderService data, ObjectMapper objectMapper) {
        this.data = data;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(6))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public TmdbDetailsDto getDetails(int movieId) {
        TmdbDetailsDto cached = cache.get(movieId);
        if (cached != null) return cached;

        TmdbDetailsDto loaded = cache.computeIfAbsent(movieId, key -> {
            Movie movie = data.getMovies().get(key);
            if (movie == null) return null;
            TmdbDetailsDto details = loadDetails(movie);
            return hasPosterOrBackdrop(details) ? details : null;
        });
        if (loaded != null) return loaded;

        Movie movie = data.getMovies().get(movieId);
        return movie == null ? TmdbDetailsDto.empty() : detailsWithGeneratedOverview(movie, null);
    }

    private TmdbDetailsDto loadDetails(Movie movie) {
        String credential = tmdbApiKey == null ? "" : tmdbApiKey.trim();
        if (isValidCredential(credential)) {
            TmdbDetailsDto authenticated = loadFromTmdbApi(movie, credential);
            if (hasPosterOrBackdrop(authenticated)) {
                return authenticated.overview() == null || authenticated.overview().isBlank()
                        ? detailsWithGeneratedOverview(movie, authenticated) : authenticated;
            }
        }

        TmdbDetailsDto imdb = loadFromImdbSuggestion(movie);
        if (hasPosterOrBackdrop(imdb)) {
            if (imdb.overview() == null || imdb.overview().isBlank()) {
                String overview = loadWikipediaOverview(movie);
                imdb = detailsWithGeneratedOverview(movie,
                        new TmdbDetailsDto(imdb.posterPath(), imdb.backdropPath(), overview, imdb.runtime()));
            }
            return imdb;
        }

        TmdbDetailsDto itunes = loadFromItunes(movie);
        if (hasPosterOrBackdrop(itunes)) {
            if (itunes.overview() == null || itunes.overview().isBlank())
                return detailsWithGeneratedOverview(movie, itunes);
            return itunes;
        }
        return null;
    }

    private TmdbDetailsDto loadFromTmdbApi(Movie movie, String credential) {
        if (movie.getTmdbId() == null || movie.getTmdbId().isBlank()) return null;
        boolean bearerToken = credential.startsWith("eyJ");
        String endpoint = "https://api.themoviedb.org/3/movie/" + movie.getTmdbId();
        URI uri = URI.create(endpoint + (bearerToken
                ? "?language=es-ES"
                : "?api_key=" + encode(credential) + "&language=es-ES"));
        HttpResponse<String> response = send(uri, bearerToken ? credential : null);
        if (response == null || response.statusCode() != 200) {
            if (response != null)
                log.warn("TMDB API request failed for tmdbId {} with HTTP status {}",
                        movie.getTmdbId(), response.statusCode());
            return null;
        }
        try {
            JsonNode json = objectMapper.readTree(response.body());
            String poster = imageUrl("w500", json.path("poster_path"));
            String backdrop = imageUrl("w1280", json.path("backdrop_path"));
            String overview = json.path("overview").asText("");
            Integer runtime = json.path("runtime").isInt() ? json.path("runtime").asInt() : null;
            return new TmdbDetailsDto(poster, backdrop, overview, runtime);
        } catch (IOException | RuntimeException exception) {
            log.warn("Could not parse TMDB response for tmdbId {}: {}",
                    movie.getTmdbId(), exception.getMessage());
            return null;
        }
    }

    private TmdbDetailsDto loadFromImdbSuggestion(Movie movie) {
        String imdbId = movie.getImdbId();
        if (imdbId != null && !imdbId.isBlank()) {
            TmdbDetailsDto exact = requestImdbSuggestion(
                    URI.create("https://v3.sg.media-imdb.com/suggestion/t/" + imdbId + ".json"),
                    movie, imdbId);
            if (hasPosterOrBackdrop(exact)) return exact;
        }

        String title = cleanTitle(movie.getTitle());
        if (title.isBlank()) return null;
        String encodedTitle = encode(title).replace("+", "%20");
        return requestImdbSuggestion(
                URI.create("https://v3.sg.media-imdb.com/suggestion/x/" + encodedTitle + ".json"),
                movie, imdbId);
    }

    private TmdbDetailsDto requestImdbSuggestion(URI uri, Movie movie, String expectedImdbId) {
        HttpResponse<String> response = send(uri, null);
        if (response == null || response.statusCode() != 200) {
            if (response != null)
                log.warn("IMDb Suggestion request failed for movieId {} with HTTP status {}",
                        movie.getMovieId(), response.statusCode());
            return null;
        }
        try {
            JsonNode results = objectMapper.readTree(response.body()).path("d");
            if (!results.isArray()) return null;
            JsonNode firstWithImage = null;
            JsonNode matchingYear = null;
            JsonNode matchingId = null;
            for (JsonNode item : results) {
                String image = item.path("i").path("imageUrl").asText("");
                if (image.isBlank()) continue;
                if (firstWithImage == null) firstWithImage = item;
                String itemId = item.path("id").asText("");
                if (expectedImdbId != null && expectedImdbId.equalsIgnoreCase(itemId)) {
                    matchingId = item;
                    break;
                }
                if (movie.getYear() > 0 && item.path("y").asInt(-1) == movie.getYear()
                        && matchingYear == null) matchingYear = item;
            }
            JsonNode selected = matchingId != null ? matchingId
                    : matchingYear != null ? matchingYear : firstWithImage;
            if (selected == null) return null;
            String poster = selected.path("i").path("imageUrl").asText("");
            if (poster.isBlank()) return null;
            return new TmdbDetailsDto(poster, null, "", null);
        } catch (IOException | RuntimeException exception) {
            log.warn("Could not parse IMDb Suggestion response for movieId {}: {}",
                    movie.getMovieId(), exception.getMessage());
            return null;
        }
    }

    private TmdbDetailsDto loadFromItunes(Movie movie) {
        String title = cleanTitle(movie.getTitle());
        if (title.isBlank()) return null;
        URI uri = URI.create("https://itunes.apple.com/search?term=" + encode(title)
                + "&media=movie&entity=movie&country=US&limit=3");
        HttpResponse<String> response = send(uri, null);
        if (response == null || response.statusCode() != 200) {
            if (response != null)
                log.warn("iTunes request failed for movieId {} with HTTP status {}",
                        movie.getMovieId(), response.statusCode());
            return null;
        }
        try {
            JsonNode results = objectMapper.readTree(response.body()).path("results");
            if (!results.isArray() || results.isEmpty()) return null;
            JsonNode selected = results.get(0);
            for (JsonNode result : results) {
                if (movie.getYear() > 0 && result.path("releaseDate").asText("")
                        .startsWith(Integer.toString(movie.getYear()))) {
                    selected = result;
                    break;
                }
            }
            String poster = selected.path("artworkUrl100").asText("")
                    .replace("100x100bb", "600x600bb");
            if (poster.isBlank()) return null;
            Integer runtime = selected.path("trackTimeMillis").canConvertToLong()
                    ? (int) (selected.path("trackTimeMillis").asLong() / 60_000L) : null;
            return new TmdbDetailsDto(poster, null, selected.path("longDescription").asText(""), runtime);
        } catch (IOException | RuntimeException exception) {
            log.warn("Could not parse iTunes response for movieId {}: {}",
                    movie.getMovieId(), exception.getMessage());
            return null;
        }
    }

    private String loadWikipediaOverview(Movie movie) {
        String title = cleanTitle(movie.getTitle()).replace(' ', '_');
        if (title.isBlank()) return "";
        URI uri = URI.create("https://en.wikipedia.org/api/rest_v1/page/summary/" + encode(title).replace("+", "%20"));
        HttpResponse<String> response = send(uri, null);
        if (response == null || response.statusCode() != 200) return "";
        try {
            return objectMapper.readTree(response.body()).path("extract").asText("");
        } catch (IOException | RuntimeException exception) {
            log.warn("Could not parse Wikipedia summary for movieId {}: {}",
                    movie.getMovieId(), exception.getMessage());
            return "";
        }
    }

    private HttpResponse<String> send(URI uri, String bearerToken) {
        try {
            waitForRateLimit();
            HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(6))
                    .header("User-Agent", USER_AGENT)
                    .GET();
            if (bearerToken != null) request.header("Authorization", "Bearer " + bearerToken);
            return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.warn("Movie metadata request interrupted for {}", uri.getHost());
            return null;
        } catch (IOException | RuntimeException exception) {
            log.warn("Movie metadata request to {} failed: {}", uri.getHost(), exception.getMessage());
            return null;
        }
    }

    private synchronized void waitForRateLimit() throws InterruptedException {
        long remaining = MIN_EXTERNAL_CALL_INTERVAL_MS - (System.currentTimeMillis() - lastExternalCallAt);
        if (remaining > 0) Thread.sleep(remaining);
        lastExternalCallAt = System.currentTimeMillis();
    }

    private TmdbDetailsDto detailsWithGeneratedOverview(Movie movie, TmdbDetailsDto details) {
        String overview = details == null ? "" : details.overview();
        if (overview == null || overview.isBlank()) {
            String genres = movie.getGenres().isEmpty() ? "una historia" : String.join(", ", movie.getGenres());
            overview = "Una película de " + genres + (movie.getYear() > 0 ? " estrenada en " + movie.getYear() : "") + ".";
        }
        return new TmdbDetailsDto(details == null ? null : details.posterPath(),
                details == null ? null : details.backdropPath(), overview,
                details == null ? null : details.runtime());
    }

    private String cleanTitle(String title) {
        String cleaned = AKA_PATTERN.matcher(title).replaceFirst("");
        cleaned = YEAR_PATTERN.matcher(cleaned).replaceFirst("");
        cleaned = PARENTHESES_PATTERN.matcher(cleaned).replaceAll("").trim();
        Matcher trailingArticle = TRAILING_ARTICLE_PATTERN.matcher(cleaned);
        return trailingArticle.matches()
                ? trailingArticle.group(2) + " " + trailingArticle.group(1).trim()
                : cleaned;
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private boolean isValidCredential(String credential) {
        if (credential == null || credential.isBlank()) return false;
        String normalized = credential.toLowerCase(java.util.Locale.ROOT);
        return !normalized.contains("pega_aqui") && !normalized.contains("placeholder")
                && !normalized.contains("your_api") && !normalized.contains("your-api")
                && !normalized.contains("change-me") && !normalized.contains("changeme")
                && !normalized.startsWith("put_") && !normalized.startsWith("insert_");
    }

    private boolean hasPosterOrBackdrop(TmdbDetailsDto details) {
        return details != null && ((details.posterPath() != null && !details.posterPath().isBlank())
                || (details.backdropPath() != null && !details.backdropPath().isBlank()));
    }

    private String imageUrl(String size, JsonNode path) {
        String value = path.asText("");
        return value.isBlank() || "null".equals(value) ? null : IMAGE_BASE + size + value;
    }
}
