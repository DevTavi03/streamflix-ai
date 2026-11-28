package com.recopeli.entregable.controller;

import com.recopeli.entregable.dto.FeedbackRequest;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.model.Rating;
import com.recopeli.entregable.ml.DecisionTreeRecommender;
import com.recopeli.entregable.service.DataLoaderService;
import com.recopeli.entregable.service.EvaluationService;
import com.recopeli.entregable.service.FeedbackService;
import com.recopeli.entregable.service.HybridRecommenderService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
public class ApiController {
    private final DataLoaderService data;
    private final HybridRecommenderService hybrid;
    private final DecisionTreeRecommender tree;
    private final EvaluationService evaluation;
    private final FeedbackService feedback;

    public ApiController(DataLoaderService data, HybridRecommenderService hybrid,
                         DecisionTreeRecommender tree, EvaluationService evaluation, FeedbackService feedback) {
        this.data = data;
        this.hybrid = hybrid;
        this.tree = tree;
        this.evaluation = evaluation;
        this.feedback = feedback;
    }

    @GetMapping("/api/users")
    public List<Map<String, Object>> users() {
        return data.getMostActiveUsers(15).stream().map(user -> {
            int userId = (int) user.get("userId");
            List<Map<String, Object>> history = data.getRatingsByUser().getOrDefault(userId, List.of()).stream()
                    .sorted(Comparator.comparingLong(Rating::timestamp).reversed()).limit(12)
                    .map(rating -> {
                        Movie movie = data.getMovies().get(rating.movieId());
                        if (movie == null) return null;
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("movieId", movie.getMovieId());
                        item.put("title", movie.getTitle());
                        item.put("rating", rating.rating());
                        item.put("year", movie.getYear());
                        item.put("genres", movie.getGenres());
                        item.put("averageRating", movie.getAverageRating());
                        item.put("imdbUrl", movie.getImdbId() == null ? null : "https://www.imdb.com/title/" + movie.getImdbId() + "/");
                        item.put("tmdbUrl", movie.getTmdbId() == null ? null : "https://www.themoviedb.org/movie/" + movie.getTmdbId());
                        return item;
                    }).filter(item -> item != null).toList();
            Map<String, Object> result = new LinkedHashMap<>(user);
            result.put("history", history);
            result.put("favoriteGenres", data.getUserGenreAverages().getOrDefault(userId, Map.of()));
            result.put("favoriteGenreNames", data.getFavoriteGenresByUser().getOrDefault(userId, Set.of()));
            return result;
        }).toList();
    }

    @GetMapping("/api/recommendations/{userId}")
    public Map<String, Object> recommendations(@PathVariable int userId,
                                                @RequestParam(defaultValue = "20") int limit) {
        requireKnownUser(userId);
        return hybrid.compare(userId, Math.max(1, Math.min(limit, 100)));
    }

    @GetMapping("/api/recommendations/chain/{movieId}")
    public Map<String, Object> chain(@PathVariable int movieId) {
        if (!data.getMovies().containsKey(movieId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Movie not found");
        return tree.exploreRecommendationChainRecursive(movieId, 3, new java.util.HashSet<>());
    }

    @GetMapping("/api/movies")
    public List<Map<String, Object>> movies(@RequestParam(defaultValue = "") String q,
                                            @RequestParam(defaultValue = "150") int limit) {
        String query = q.toLowerCase(java.util.Locale.ROOT);
        return data.getMovies().values().stream()
                .filter(movie -> query.isBlank() || movie.getTitle().toLowerCase(java.util.Locale.ROOT).contains(query))
                .sorted(Comparator.comparingInt(Movie::getRatingCount).reversed())
                .limit(Math.max(1, Math.min(limit, 300)))
                .map(movie -> {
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
                })
                .toList();
    }

    @GetMapping("/api/analytics/evaluation")
    public Map<String, Object> analytics() {
        return evaluation.getMetrics();
    }

    @PostMapping("/api/feedback")
    public Map<String, Object> submitFeedback(@RequestBody FeedbackRequest request) {
        if (request == null || request.score() < 1 || request.score() > 5)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Score must be from 1 to 5");
        return Map.of("message", "Gracias por tu opinión", "feedback", feedback.add(request.score(), request.comment()));
    }

    @GetMapping("/api/feedback/summary")
    public Object feedbackSummary() { return feedback.summary(); }

    private void requireKnownUser(int userId) {
        Set<Integer> users = data.getRatingsByUser().keySet();
        if (!users.contains(userId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found");
    }
}
