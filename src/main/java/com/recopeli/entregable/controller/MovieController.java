package com.recopeli.entregable.controller;

import com.recopeli.entregable.dto.TmdbDetailsDto;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.service.DataLoaderService;
import com.recopeli.entregable.service.TmdbService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class MovieController {
    private final DataLoaderService data;
    private final TmdbService tmdb;

    public MovieController(DataLoaderService data, TmdbService tmdb) {
        this.data = data;
        this.tmdb = tmdb;
    }

    @GetMapping("/api/movies/{movieId}/tmdb")
    public TmdbDetailsDto tmdbDetails(@PathVariable int movieId) {
        if (!data.getMovies().containsKey(movieId))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        return tmdb.getDetails(movieId);
    }

    @GetMapping("/api/movies/catalog")
    public Map<String, Object> catalog(@RequestParam(defaultValue = "") String genre,
                                       @RequestParam(defaultValue = "") String query,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "20") int size) {
        if (page < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "page must be zero or greater");
        int pageSize = Math.max(1, Math.min(size, 100));
        String normalizedQuery = query.toLowerCase(java.util.Locale.ROOT).trim();
        List<Movie> filtered = data.getMovies().values().stream()
                .filter(movie -> genre.isBlank() || movie.getGenres().contains(genre))
                .filter(movie -> normalizedQuery.isBlank()
                        || movie.getTitle().toLowerCase(java.util.Locale.ROOT).contains(normalizedQuery))
                .sorted(Comparator.comparingDouble(Movie::getAverageRating).reversed()
                        .thenComparing(Comparator.comparingInt(Movie::getRatingCount).reversed()))
                .toList();
        int from = (int) Math.min((long) page * pageSize, filtered.size());
        int to = Math.min(from + pageSize, filtered.size());
        List<Map<String, Object>> items = filtered.subList(from, to).stream().map(this::catalogItem).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("page", page);
        result.put("size", pageSize);
        result.put("totalElements", filtered.size());
        result.put("totalPages", (int) Math.ceil(filtered.size() / (double) pageSize));
        result.put("hasMore", to < filtered.size());
        return result;
    }

    @GetMapping("/api/movies/genres")
    public Map<String, Object> genres() {
        List<String> available = data.getMovies().values().stream()
                .flatMap(movie -> movie.getGenres().stream()).distinct().sorted().toList();
        Map<String, List<Map<String, Object>>> carousels = new LinkedHashMap<>();
        for (String genre : available) {
            List<Map<String, Object>> best = data.getMovies().values().stream()
                    .filter(movie -> movie.getGenres().contains(genre))
                    .sorted(Comparator.comparingDouble(Movie::getAverageRating).reversed()
                            .thenComparing(Comparator.comparingInt(Movie::getRatingCount).reversed()))
                    .limit(12).map(this::catalogItem).toList();
            carousels.put(genre, best);
        }
        return Map.of("genres", available, "carousels", carousels);
    }

    private Map<String, Object> catalogItem(Movie movie) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("movieId", movie.getMovieId());
        item.put("title", movie.getTitle());
        item.put("year", movie.getYear());
        item.put("genres", movie.getGenres());
        item.put("averageRating", movie.getAverageRating());
        item.put("ratingCount", movie.getRatingCount());
        item.put("imdbUrl", movie.getImdbId() == null ? null : "https://www.imdb.com/title/" + movie.getImdbId() + "/");
        item.put("tmdbUrl", movie.getTmdbId() == null ? null : "https://www.themoviedb.org/movie/" + movie.getTmdbId());
        return item;
    }
}
