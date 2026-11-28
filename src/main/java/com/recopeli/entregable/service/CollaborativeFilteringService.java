package com.recopeli.entregable.service;

import com.recopeli.entregable.model.Rating;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class CollaborativeFilteringService {
    private final DataLoaderService data;
    public CollaborativeFilteringService(DataLoaderService data) { this.data = data; }

    public Map<Integer, Double> scores(int userId) {
        List<Rating> ownRatings = data.getRatingsByUser().getOrDefault(userId, List.of());
        if (ownRatings.size() < 3) return Map.of();
        Map<Integer, Double> own = ownRatings.stream().collect(Collectors.toMap(Rating::movieId, Rating::rating));
        Set<Integer> watched = own.keySet();
        double ownMean = data.getUserAverages().getOrDefault(userId, data.getGlobalAverage());
        Map<Integer, Double> weightedSums = new HashMap<>(), weights = new HashMap<>();
        data.getRatingsByUser().forEach((neighborId, neighborRatings) -> {
            if (neighborId == userId) return;
            double similarity = pearson(own, ownMean, neighborRatings, data.getUserAverages().getOrDefault(neighborId, data.getGlobalAverage()));
            if (similarity <= 0.05) return;
            for (Rating rating : neighborRatings) {
                if (!watched.contains(rating.movieId())) {
                    weightedSums.merge(rating.movieId(), similarity * (rating.rating()
                            - data.getUserAverages().getOrDefault(neighborId, data.getGlobalAverage())), Double::sum);
                    weights.merge(rating.movieId(), Math.abs(similarity), Double::sum);
                }
            }
        });
        Map<Integer, Double> scores = new HashMap<>();
        weightedSums.forEach((movieId, sum) -> {
            double prediction = ownMean + sum / weights.get(movieId);
            scores.put(movieId, Math.max(0, Math.min(5, prediction)) / 5.0);
        });
        return scores;
    }

    public double score(int userId, int movieId) { return scores(userId).getOrDefault(movieId, 0.0); }

    private double pearson(Map<Integer, Double> own, double ownMean, List<Rating> neighborRatings, double neighborMean) {
        double covariance = 0, ownVariance = 0, neighborVariance = 0;
        int common = 0;
        for (Rating rating : neighborRatings) {
            Double ownRating = own.get(rating.movieId());
            if (ownRating == null) continue;
            double a = ownRating - ownMean, b = rating.rating() - neighborMean;
            covariance += a * b;
            ownVariance += a * a;
            neighborVariance += b * b;
            common++;
        }
        if (common < 2 || ownVariance == 0 || neighborVariance == 0) return 0;
        return covariance / Math.sqrt(ownVariance * neighborVariance);
    }

    public List<Integer> topNeighbors(int userId, int limit) {
        Map<Integer, Double> own = data.getRatingsByUser().getOrDefault(userId, List.of()).stream()
                .collect(Collectors.toMap(Rating::movieId, Rating::rating));
        double mean = data.getUserAverages().getOrDefault(userId, data.getGlobalAverage());
        return data.getRatingsByUser().entrySet().stream().filter(entry -> entry.getKey() != userId)
                .map(entry -> Map.entry(entry.getKey(), pearson(own, mean, entry.getValue(),
                        data.getUserAverages().getOrDefault(entry.getKey(), data.getGlobalAverage()))))
                .filter(entry -> entry.getValue() > 0)
                .sorted(Map.Entry.<Integer, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(limit).map(Map.Entry::getKey).toList();
    }
}
