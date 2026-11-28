package com.recopeli.entregable.ml;

import com.recopeli.entregable.dto.RecommendationDto;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.model.Rating;
import com.recopeli.entregable.service.BaselineRecommenderService;
import com.recopeli.entregable.service.ContentBasedService;
import com.recopeli.entregable.service.DataLoaderService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class DecisionTreeRecommender {
    public static final List<String> FEATURES = List.of("Afinidad de género", "Rating histórico",
            "Popularidad", "Coincidencia de tags", "Década");
    private static final int TRAINING_LIMIT = 2_500;
    private final DataLoaderService data;
    private final ContentBasedService content;
    private final Map<String, Double> featureImportance = new LinkedHashMap<>();
    private final Map<Integer, Set<String>> userTagProfiles = new ConcurrentHashMap<>();
    private DecisionNode root;
    private int maximumPopularity = 1;

    public DecisionTreeRecommender(DataLoaderService data, ContentBasedService content) {
        this.data = data;
        this.content = content;
    }

    @PostConstruct
    public synchronized void train() {
        maximumPopularity = data.getRatingsByMovie().values().stream().mapToInt(List::size).max().orElse(1);
        featureImportance.clear();
        FEATURES.forEach(feature -> featureImportance.put(feature, 0.0));
        List<double[]> rows = new ArrayList<>();
        for (Rating rating : data.getRatings()) {
            rows.add(Arrays.copyOf(features(rating.userId(), rating.movieId(), rating.rating()), 6));
            if (rows.size() >= TRAINING_LIMIT) break;
        }
        root = buildTreeRecursive(rows, 0);
        double total = featureImportance.values().stream().mapToDouble(Double::doubleValue).sum();
        if (total > 0) featureImportance.replaceAll((feature, value) -> value / total);
    }

    public double[] features(int userId, int movieId) { return features(userId, movieId, 0); }

    private double[] features(int userId, int movieId, double labelRating) {
        Movie movie = data.getMovies().get(movieId);
        if (movie == null) return new double[]{0, 0, 0, 0, 0, labelRating >= 4 ? 1 : 0};
        Map<String, Double> genres = data.getUserGenreAverages().getOrDefault(userId, Map.of());
        Set<String> favoriteGenres = data.getFavoriteGenresByUser().getOrDefault(userId, Set.of());
        double genreAffinity = movie.getGenres().stream()
                .mapToDouble(genre -> genres.getOrDefault(genre, favoriteGenres.contains(genre) ? 4.5 : 0.0))
                .average().orElse(0) / 5.0;
        double historical = data.getUserAverages().getOrDefault(userId, data.getGlobalAverage()) / 5.0;
        double popularity = Math.log1p(data.getRatingsByMovie().getOrDefault(movieId, List.of()).size()) /
                Math.log1p(maximumPopularity);
        Set<String> userTags = userTagProfiles.computeIfAbsent(userId, this::collectUserTags);
        double tagMatch = movie.getTags().isEmpty() ? 0 : movie.getTags().stream().filter(userTags::contains).count() / (double) movie.getTags().size();
        double decade = movie.getYear() == 0 ? 0 : (movie.getYear() / 10 * 10) / 2020.0;
        return new double[]{genreAffinity, historical, popularity, tagMatch, decade, labelRating >= 4.0 ? 1.0 : 0.0};
    }

    private Set<String> collectUserTags(int userId) {
        Set<String> tags = new HashSet<>();
        for (Rating rating : data.getRatingsByUser().getOrDefault(userId, List.of())) {
            if (rating.rating() >= 4) {
                Movie liked = data.getMovies().get(rating.movieId());
                if (liked != null) tags.addAll(liked.getTags());
            }
        }
        return Set.copyOf(tags);
    }

    public void invalidateUserProfile(int userId) {
        userTagProfiles.remove(userId);
    }

    public synchronized DecisionNode buildTreeRecursive(List<double[]> examples, int depth) {
        int positive = (int) examples.stream().filter(row -> row[5] >= 0.5).count();
        DecisionNode node = new DecisionNode();
        node.probability = examples.isEmpty() ? 0 : positive / (double) examples.size();
        node.samples = examples.size();
        if (examples.size() < 30 || depth >= 5 || positive == 0 || positive == examples.size()) return node;

        double parentEntropy = entropy(positive, examples.size() - positive);
        double bestGain = 0, bestThreshold = 0;
        int bestFeature = -1;
        for (int feature = 0; feature < 5; feature++) {
            final int index = feature;
            double[] values = examples.stream().mapToDouble(row -> row[index]).sorted().toArray();
            int candidates = Math.min(20, values.length - 1);
            for (int point = 1; point <= candidates; point++) {
                int offset = point * (values.length - 1) / (candidates + 1);
                double threshold = (values[offset] + values[offset + 1]) / 2.0;
                int leftPositive = 0, leftCount = 0;
                for (double[] example : examples) {
                    if (example[feature] <= threshold) {
                        leftCount++;
                        if (example[5] >= 0.5) leftPositive++;
                    }
                }
                int rightCount = examples.size() - leftCount;
                if (leftCount == 0 || rightCount == 0) continue;
                int rightPositive = positive - leftPositive;
                double gain = parentEntropy - leftCount / (double) examples.size() * entropy(leftPositive, leftCount - leftPositive)
                        - rightCount / (double) examples.size() * entropy(rightPositive, rightCount - rightPositive);
                if (gain > bestGain) {
                    bestGain = gain;
                    bestFeature = feature;
                    bestThreshold = threshold;
                }
            }
        }
        if (bestFeature < 0 || bestGain <= 1e-8) return node;
        List<double[]> left = new ArrayList<>(), right = new ArrayList<>();
        for (double[] example : examples) (example[bestFeature] <= bestThreshold ? left : right).add(example);
        if (left.isEmpty() || right.isEmpty()) return node;
        node.feature = bestFeature;
        node.threshold = bestThreshold;
        featureImportance.merge(FEATURES.get(bestFeature), bestGain * examples.size(), Double::sum);
        node.left = buildTreeRecursive(left, depth + 1);
        node.right = buildTreeRecursive(right, depth + 1);
        return node;
    }

    public synchronized Prediction predict(int userId, int movieId) {
        if (root == null) train();
        return predictRecursive(root, features(userId, movieId), new ArrayList<>());
    }

    public synchronized Prediction predictRecursive(DecisionNode node, double[] values, List<String> path) {
        if (node.feature < 0) {
            path.add(node.probability >= 0.5 ? "Recomendada" : "No recomendada");
            return new Prediction(node.probability, String.join(" -> ", path));
        }
        boolean left = values[node.feature] <= node.threshold;
        String decision = FEATURES.get(node.feature) + (left ? " <= " : " > ") + String.format("%.2f", node.threshold);
        path.add(decision);
        return predictRecursive(left ? node.left : node.right, values, path);
    }

    public synchronized Map<String, Double> getFeatureImportance() { return Map.copyOf(featureImportance); }

    public Map<String, Object> exploreRecommendationChainRecursive(int movieId, int depth, Set<Integer> visited) {
        return exploreRecommendationChainRecursive(movieId, depth, visited, 1.0);
    }

    private Map<String, Object> exploreRecommendationChainRecursive(int movieId, int depth, Set<Integer> visited,
                                                                    double incomingSimilarity) {
        Movie movie = data.getMovies().get(movieId);
        if (movie == null || !visited.add(movieId)) return Map.of();
        List<Map<String, Object>> children = new ArrayList<>();
        if (depth > 0) {
            data.getMovies().values().stream().filter(candidate -> candidate.getMovieId() != movieId)
                    .filter(candidate -> !visited.contains(candidate.getMovieId()))
                    .map(candidate -> Map.entry(candidate, content.similarity(movieId, candidate.getMovieId())))
                    .filter(entry -> entry.getValue() > 0)
                    .sorted(Map.Entry.<Movie, Double>comparingByValue(Comparator.reverseOrder()))
                    .limit(2)
                    .forEach(entry -> {
                        Map<String, Object> child = exploreRecommendationChainRecursive(entry.getKey().getMovieId(),
                                depth - 1, visited, entry.getValue());
                        if (!child.isEmpty()) children.add(child);
                    });
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("movieId", movie.getMovieId());
        node.put("title", movie.getTitle());
        node.put("year", movie.getYear());
        node.put("similarity", incomingSimilarity);
        node.put("children", children);
        return node;
    }

    public List<RecommendationDto> mergeSort(List<RecommendationDto> values) {
        if (values.size() < 2) return new ArrayList<>(values);
        int middle = values.size() / 2;
        List<RecommendationDto> left = mergeSort(values.subList(0, middle));
        List<RecommendationDto> right = mergeSort(values.subList(middle, values.size()));
        List<RecommendationDto> merged = new ArrayList<>(values.size());
        int i = 0, j = 0;
        while (i < left.size() && j < right.size())
            merged.add(left.get(i).score() >= right.get(j).score() ? left.get(i++) : right.get(j++));
        merged.addAll(left.subList(i, left.size()));
        merged.addAll(right.subList(j, right.size()));
        return merged;
    }

    private double entropy(int positives, int negatives) {
        int total = positives + negatives;
        if (total == 0 || positives == 0 || negatives == 0) return 0;
        double p = positives / (double) total, n = negatives / (double) total;
        return -p * (Math.log(p) / Math.log(2)) - n * (Math.log(n) / Math.log(2));
    }

    public record Prediction(double probability, String explanation) {}

    public static class DecisionNode {
        private int feature = -1;
        private double threshold;
        private double probability;
        private int samples;
        private DecisionNode left;
        private DecisionNode right;
        public int getFeature() { return feature; }
        public double getThreshold() { return threshold; }
        public double getProbability() { return probability; }
        public int getSamples() { return samples; }
        public DecisionNode getLeft() { return left; }
        public DecisionNode getRight() { return right; }
    }
}
