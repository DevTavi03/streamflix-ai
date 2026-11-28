package com.recopeli.entregable.controller;

import com.recopeli.entregable.dto.NewUserOnboardingRequest;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.model.Rating;
import com.recopeli.entregable.service.CollaborativeFilteringService;
import com.recopeli.entregable.service.ContentBasedService;
import com.recopeli.entregable.service.DataLoaderService;
import com.recopeli.entregable.service.HybridRecommenderService;
import com.recopeli.entregable.ml.DecisionTreeRecommender;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
public class RecommendationController {
    private final DataLoaderService data;
    private final HybridRecommenderService hybrid;
    private final ContentBasedService content;
    private final CollaborativeFilteringService collaborative;
    private final DecisionTreeRecommender tree;

    public RecommendationController(DataLoaderService data, HybridRecommenderService hybrid,
                                    ContentBasedService content, CollaborativeFilteringService collaborative,
                                    DecisionTreeRecommender tree) {
        this.data = data;
        this.hybrid = hybrid;
        this.content = content;
        this.collaborative = collaborative;
        this.tree = tree;
    }

    @GetMapping("/api/movies/onboarding-samples")
    public Map<String, Object> onboardingSamples() {
        List<Movie> popular = data.getMovies().values().stream()
                .sorted(Comparator.comparingInt(Movie::getRatingCount).reversed()).toList();
        Set<String> genres = new LinkedHashSet<>();
        data.getMovies().values().forEach(movie -> genres.addAll(movie.getGenres()));
        List<Movie> selected = new ArrayList<>();
        Set<Integer> selectedIds = new HashSet<>();
        for (String genre : genres) {
            popular.stream().filter(movie -> movie.getGenres().contains(genre))
                    .filter(movie -> selectedIds.add(movie.getMovieId()))
                    .findFirst().ifPresent(selected::add);
            if (selected.size() == 12) break;
        }
        for (Movie movie : popular) {
            if (selected.size() == 12) break;
            if (selectedIds.add(movie.getMovieId())) selected.add(movie);
        }
        List<Map<String, Object>> movieSamples = selected.stream().map(movie -> Map.<String, Object>of(
                "movieId", movie.getMovieId(), "title", movie.getTitle(), "year", movie.getYear(),
                "genres", movie.getGenres(), "ratingCount", movie.getRatingCount())).toList();
        return Map.of("genres", genres.stream().sorted().toList(), "movies", movieSamples);
    }

    @PostMapping("/api/users/onboarding")
    public Map<String, Object> onboard(@RequestBody NewUserOnboardingRequest request) {
        if (request == null || request.name() == null || request.name().isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Name is required");
        if (request.favoriteGenres() == null || request.favoriteGenres().isEmpty()
                || request.favoriteGenres().size() > 4)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose between 1 and 4 favorite genres");
        Set<String> availableGenres = new HashSet<>();
        data.getMovies().values().forEach(movie -> availableGenres.addAll(movie.getGenres()));
        Set<String> favorites = new LinkedHashSet<>();
        for (String genre : request.favoriteGenres()) {
            if (genre == null || !availableGenres.contains(genre))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown favorite genre: " + genre);
            favorites.add(genre);
        }
        if (favorites.isEmpty() || favorites.size() > 4)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose between 1 and 4 distinct genres");
        Map<Integer, Double> initialRatings = request.initialRatings() == null ? Map.of() : request.initialRatings();
        validateRatings(initialRatings);
        int userId = data.registerUser(request.name(), favorites, initialRatings);
        content.invalidateUserProfile(userId);
        tree.invalidateUserProfile(userId);
        String mode = initialRatings.size() < 3 ? "Cold-Start por Géneros" : "Modelo Híbrido Activo";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userId", userId);
        result.put("name", request.name().trim());
        result.put("mode", mode);
        result.put("recommendations", hybrid.recommend(userId, 20));
        result.put("history", history(userId));
        result.put("ratingCount", data.getRatingsByUser().get(userId).size());
        result.put("averageRating", data.getUserAverages().getOrDefault(userId, 0.0));
        return result;
    }

    @PostMapping("/api/users/{userId}/rate")
    public Map<String, Object> rate(@PathVariable int userId, @RequestBody RatingRequest request) {
        if (!data.getRatingsByUser().containsKey(userId))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
        if (request == null || request.movieId() == null || request.rating() == null
                || !Double.isFinite(request.rating()) || request.rating() < 1 || request.rating() > 5)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "movieId and a rating from 1 to 5 are required");
        validateRatings(Map.of(request.movieId(), request.rating()));
        try {
            data.addOrUpdateRating(userId, request.movieId(), request.rating());
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
        }
        content.invalidateUserProfile(userId);
        tree.invalidateUserProfile(userId);
        Map<String, Object> result = new LinkedHashMap<>(hybrid.compare(userId, 20));
        result.put("history", history(userId));
        result.put("ratingCount", data.getRatingsByUser().get(userId).size());
        result.put("averageRating", data.getUserAverages().getOrDefault(userId, 0.0));
        return result;
    }

    private void validateRatings(Map<Integer, Double> ratings) {
        for (Map.Entry<Integer, Double> entry : ratings.entrySet()) {
            if (entry.getKey() == null || !data.getMovies().containsKey(entry.getKey()))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown movieId: " + entry.getKey());
            Double rating = entry.getValue();
            if (rating == null || !Double.isFinite(rating) || rating < 1 || rating > 5)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ratings must be from 1 to 5");
        }
    }

    private List<Map<String, Object>> history(int userId) {
        return data.getRatingsByUser().getOrDefault(userId, List.of()).stream()
                .sorted(Comparator.comparingLong(Rating::timestamp).reversed())
                .limit(12).map(rating -> {
                    Movie movie = data.getMovies().get(rating.movieId());
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("movieId", rating.movieId());
                    item.put("title", movie == null ? "Película " + rating.movieId() : movie.getTitle());
                    item.put("rating", rating.rating());
                    item.put("year", movie == null ? 0 : movie.getYear());
                    item.put("genres", movie == null ? List.of() : movie.getGenres());
                    item.put("averageRating", movie == null ? 0 : movie.getAverageRating());
                    item.put("imdbUrl", movie == null || movie.getImdbId() == null ? null : "https://www.imdb.com/title/" + movie.getImdbId() + "/");
                    item.put("tmdbUrl", movie == null || movie.getTmdbId() == null ? null : "https://www.themoviedb.org/movie/" + movie.getTmdbId());
                    return item;
                }).toList();
    }

    public record RatingRequest(Integer movieId, Double rating) {}
}
