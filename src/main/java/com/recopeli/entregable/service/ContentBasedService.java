package com.recopeli.entregable.service;

import com.recopeli.entregable.dto.RecommendationDto;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.model.Rating;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ContentBasedService {
    private final DataLoaderService data;
    private final Map<Integer, Map<String, Double>> userProfiles = new ConcurrentHashMap<>();
    private final Map<Integer, Map<String, Double>> movieVectors = new ConcurrentHashMap<>();
    public ContentBasedService(DataLoaderService data) { this.data = data; }

    public double score(int userId, int movieId) {
        Movie target = data.getMovies().get(movieId);
        if (target == null) return 0;
        return cosine(userProfiles.computeIfAbsent(userId, this::profileForUser),
                movieVectors.computeIfAbsent(movieId, ignored -> vector(target)));
    }

    private Map<String, Double> profileForUser(int userId) {
        Map<String, Double> profile = new HashMap<>();
        data.getFavoriteGenresByUser().getOrDefault(userId, Set.of())
                .forEach(genre -> profile.merge("g:" + genre, 1.0, Double::sum));
        for (Rating rating : data.getRatingsByUser().getOrDefault(userId, List.of())) {
            if (rating.rating() < 4.0) continue;
            Movie liked = data.getMovies().get(rating.movieId());
            if (liked == null) continue;
            double weight = rating.rating() / 5.0;
            liked.getGenres().forEach(genre -> profile.merge("g:" + genre, weight, Double::sum));
            liked.getTags().forEach(tag -> profile.merge("t:" + tag, weight, Double::sum));
        }
        return Map.copyOf(profile);
    }

    public void invalidateUserProfile(int userId) {
        userProfiles.remove(userId);
    }

    public List<RecommendationDto> recommend(int userId, int limit) {
        Set<Integer> watched = data.getWatchedByUser().getOrDefault(userId, Set.of());
        List<RecommendationDto> results = new ArrayList<>();
        for (Movie movie : data.getMovies().values()) {
            if (watched.contains(movie.getMovieId())) continue;
            double score = score(userId, movie.getMovieId());
            results.add(new RecommendationDto(movie.getMovieId(), movie.getTitle(), movie.getYear(),
                    List.copyOf(movie.getGenres()), score, "Similitud de géneros y etiquetas con películas valoradas",
                    BaselineRecommenderService.imdbUrl(movie), BaselineRecommenderService.tmdbUrl(movie)));
        }
        results.sort((left, right) -> Double.compare(right.score(), left.score()));
        return results.stream().limit(Math.max(0, limit)).toList();
    }

    public double similarity(int firstId, int secondId) {
        Movie first = data.getMovies().get(firstId);
        Movie second = data.getMovies().get(secondId);
        if (first == null || second == null) return 0;
        return cosine(movieVectors.computeIfAbsent(firstId, ignored -> vector(first)),
                movieVectors.computeIfAbsent(secondId, ignored -> vector(second)));
    }

    private Map<String, Double> vector(Movie movie) {
        Map<String, Double> vector = new HashMap<>();
        movie.getGenres().forEach(genre -> vector.put("g:" + genre, 1.0));
        movie.getTags().forEach(tag -> vector.put("t:" + tag, 1.0));
        return vector;
    }

    private double cosine(Map<String, Double> first, Map<String, Double> second) {
        if (first.isEmpty() || second.isEmpty()) return 0;
        double dot = 0, firstNorm = 0, secondNorm = 0;
        for (double value : first.values()) firstNorm += value * value;
        for (double value : second.values()) secondNorm += value * value;
        for (Map.Entry<String, Double> entry : first.entrySet())
            dot += entry.getValue() * second.getOrDefault(entry.getKey(), 0.0);
        return firstNorm == 0 || secondNorm == 0 ? 0 : dot / Math.sqrt(firstNorm * secondNorm);
    }
}
