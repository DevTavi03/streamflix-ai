package com.recopeli.entregable.service;

import com.recopeli.entregable.ml.DecisionTreeRecommender;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.model.Rating;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class EvaluationService {
    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);
    private final DataLoaderService data;
    private final DecisionTreeRecommender tree;
    private final AtomicBoolean evaluationStarted = new AtomicBoolean();
    private volatile Map<String, Object> metrics = Map.of(
            "ready", false, "status", "calculating", "folds", 5, "sampleSize", 0);

    public EvaluationService(DataLoaderService data, DecisionTreeRecommender tree) {
        this.data = data;
        this.tree = tree;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void evaluateAfterStartup() {
        if (!evaluationStarted.compareAndSet(false, true)) return;
        Thread evaluator = new Thread(this::evaluate, "streamflix-evaluation");
        evaluator.setDaemon(true);
        evaluator.start();
    }

    private void evaluate() {
        long startedAt = System.nanoTime();
        log.info("Starting background 5-fold evaluation");
        try {
            runEvaluation();
            log.info("Background 5-fold evaluation completed in {} ms",
                    (System.nanoTime() - startedAt) / 1_000_000);
        } catch (RuntimeException exception) {
            log.error("Background 5-fold evaluation failed", exception);
            metrics = Map.of("ready", true, "status", "failed", "folds", 5,
                    "sampleSize", 0, "message", "Evaluation failed: " + String.valueOf(exception.getMessage()));
        }
    }

    private void runEvaluation() {
        List<Rating> sample = stratifiedSample(data.getRatings(), 2_500);
        if (sample.isEmpty()) {
            metrics = Map.of("ready", true, "status", "complete", "folds", 5,
                    "sampleSize", 0, "message", "No hay ratings disponibles");
            return;
        }
        double baselineSquared = 0, baselineAbsolute = 0, hybridSquared = 0, hybridAbsolute = 0;
        long baselineNanos = 0, hybridNanos = 0;
        int observations = 0, correctTree = 0, treeTotal = 0;
        double baselinePrecisionSum = 0, baselineRecallSum = 0;
        double hybridPrecisionSum = 0, hybridRecallSum = 0;
        int rankingUsers = 0;
        for (int fold = 0; fold < 5; fold++) {
            List<Rating> test = new ArrayList<>();
            Set<Rating> heldOut = new HashSet<>();
            for (int index = fold; index < sample.size(); index += 5) {
                test.add(sample.get(index));
                heldOut.add(sample.get(index));
            }
            FoldData training = trainingData(heldOut);
            List<double[]> trainingRows = new ArrayList<>();
            for (int index = 0; index < sample.size(); index++) {
                if (index % 5 == fold) continue;
                Rating rating = sample.get(index);
                double[] row = treeFeatures(rating.userId(), rating.movieId(), training);
                row[5] = rating.rating() >= 4 ? 1 : 0;
                trainingRows.add(row);
            }
            DecisionTreeRecommender.DecisionNode foldTree = tree.buildTreeRecursive(trainingRows, 0);
            Map<Integer, List<ScoredComparison>> rankings = new HashMap<>();
            for (Rating rating : test) {
                long started = System.nanoTime();
                double baseline = bayesian(training.movieSums.getOrDefault(rating.movieId(), 0.0),
                        training.movieCounts.getOrDefault(rating.movieId(), 0), training.globalAverage);
                baselineNanos += System.nanoTime() - started;

                started = System.nanoTime();
                double userAverage = training.userSums.getOrDefault(rating.userId(), 0.0)
                        / Math.max(1, training.userCounts.getOrDefault(rating.userId(), 0));
                double contentScore = genreContentScore(rating.userId(), rating.movieId(), training.userGenreSums,
                        training.userGenreCounts);
                double[] features = treeFeatures(rating.userId(), rating.movieId(), training);
                double treeProbability = tree.predictRecursive(foldTree, features, new ArrayList<>()).probability();
                double hybrid = clamp(0.45 * baseline + 0.25 * userAverage + 0.20 * contentScore * 5
                        + 0.10 * treeProbability * 5, 0, 5);
                hybridNanos += System.nanoTime() - started;

                double baselineError = baseline - rating.rating();
                double hybridError = hybrid - rating.rating();
                baselineSquared += baselineError * baselineError;
                baselineAbsolute += Math.abs(baselineError);
                hybridSquared += hybridError * hybridError;
                hybridAbsolute += Math.abs(hybridError);
                observations++;
                if ((treeProbability >= 0.5) == (rating.rating() >= 4)) correctTree++;
                treeTotal++;
                rankings.computeIfAbsent(rating.userId(), ignored -> new ArrayList<>())
                        .add(new ScoredComparison(rating.rating() >= 4, baseline, hybrid));
            }
            for (List<ScoredComparison> userTests : rankings.values()) {
                double[] baselineRanking = rankingMetrics(userTests, true);
                double[] hybridRanking = rankingMetrics(userTests, false);
                baselinePrecisionSum += baselineRanking[0];
                baselineRecallSum += baselineRanking[1];
                hybridPrecisionSum += hybridRanking[0];
                hybridRecallSum += hybridRanking[1];
                rankingUsers++;
            }
        }
        tree.train();
        Map<String, Object> baselineMetrics = Map.of("rmse", Math.sqrt(baselineSquared / observations),
                "mae", baselineAbsolute / observations, "precisionAt10", baselinePrecisionSum / Math.max(1, rankingUsers),
                "recallAt10", baselineRecallSum / Math.max(1, rankingUsers),
                "executionTimeMs", baselineNanos / 1_000_000.0);
        Map<String, Object> hybridMetrics = Map.of("rmse", Math.sqrt(hybridSquared / observations),
                "mae", hybridAbsolute / observations, "precisionAt10", hybridPrecisionSum / Math.max(1, rankingUsers),
                "recallAt10", hybridRecallSum / Math.max(1, rankingUsers),
                "executionTimeMs", hybridNanos / 1_000_000.0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("status", "complete");
        result.put("folds", 5);
        result.put("sampleSize", sample.size());
        result.put("treeAccuracy", correctTree / (double) Math.max(1, treeTotal));
        result.put("baseline", baselineMetrics);
        result.put("hybrid", hybridMetrics);
        result.put("featureImportance", tree.getFeatureImportance());
        result.put("correlations", Map.of("genreRatingAverages", data.getGenreAverages(),
                "genreRatingCounts", data.getGenreRatingCounts()));
        result.put("data", data.getStatistics());
        metrics = Map.copyOf(result);
    }

    private List<Rating> stratifiedSample(List<Rating> ratings, int requested) {
        List<Rating> positive = new ArrayList<>(), negative = new ArrayList<>();
        for (Rating rating : ratings) (rating.rating() >= 4 ? positive : negative).add(rating);
        int size = Math.min(requested, ratings.size());
        int positiveTarget = (int) Math.round(size * positive.size() / (double) ratings.size());
        int negativeTarget = size - positiveTarget;
        Random random = new Random(42);
        Collections.shuffle(positive, random);
        Collections.shuffle(negative, random);
        List<Rating> sample = new ArrayList<>(size);
        sample.addAll(positive.subList(0, Math.min(positiveTarget, positive.size())));
        sample.addAll(negative.subList(0, Math.min(negativeTarget, negative.size())));
        Collections.shuffle(sample, random);
        return sample;
    }

    private FoldData trainingData(Set<Rating> heldOut) {
        FoldData result = new FoldData();
        Map<Integer, Map<String, Double>> userGenreSums = new HashMap<>();
        Map<Integer, Map<String, Integer>> userGenreCounts = new HashMap<>();
        double total = 0;
        for (Rating rating : data.getRatings()) {
            if (heldOut.contains(rating)) continue;
            result.userSums.merge(rating.userId(), rating.rating(), Double::sum);
            result.userCounts.merge(rating.userId(), 1, Integer::sum);
            result.movieSums.merge(rating.movieId(), rating.rating(), Double::sum);
            result.movieCounts.merge(rating.movieId(), 1, Integer::sum);
            total += rating.rating();
            Movie movie = data.getMovies().get(rating.movieId());
            if (movie != null) for (String genre : movie.getGenres()) {
                userGenreSums.computeIfAbsent(rating.userId(), ignored -> new HashMap<>()).merge(genre, rating.rating(), Double::sum);
                userGenreCounts.computeIfAbsent(rating.userId(), ignored -> new HashMap<>()).merge(genre, 1, Integer::sum);
                if (rating.rating() >= 4)
                    result.userTags.computeIfAbsent(rating.userId(), ignored -> new HashSet<>()).addAll(movie.getTags());
            }
        }
        result.globalAverage = total / Math.max(1, data.getRatings().size() - heldOut.size());
        result.userGenreSums = userGenreSums;
        result.userGenreCounts = userGenreCounts;
        result.maximumMovieCount = result.movieCounts.values().stream().mapToInt(Integer::intValue).max().orElse(1);
        return result;
    }

    private double[] treeFeatures(int userId, int movieId, FoldData training) {
        Movie movie = data.getMovies().get(movieId);
        if (movie == null) return new double[6];
        Map<String, Double> genreSums = training.userGenreSums.getOrDefault(userId, Map.of());
        Map<String, Integer> genreCounts = training.userGenreCounts.getOrDefault(userId, Map.of());
        double genreAffinity = movie.getGenres().stream().mapToDouble(genre ->
                genreSums.getOrDefault(genre, 0.0) / Math.max(1, genreCounts.getOrDefault(genre, 0)))
                .average().orElse(0) / 5.0;
        double historical = training.userSums.getOrDefault(userId, training.globalAverage)
                / Math.max(1, training.userCounts.getOrDefault(userId, 0)) / 5.0;
        double popularity = Math.log1p(training.movieCounts.getOrDefault(movieId, 0))
                / Math.log1p(training.maximumMovieCount);
        Set<String> tags = training.userTags.getOrDefault(userId, Set.of());
        double tagMatch = movie.getTags().isEmpty() ? 0
                : movie.getTags().stream().filter(tags::contains).count() / (double) movie.getTags().size();
        double decade = movie.getYear() == 0 ? 0 : (movie.getYear() / 10 * 10) / 2020.0;
        return new double[]{genreAffinity, historical, popularity, tagMatch, decade, 0};
    }

    private double genreContentScore(int userId, int movieId, Map<Integer, Map<String, Double>> sums,
                                     Map<Integer, Map<String, Integer>> counts) {
        Movie movie = data.getMovies().get(movieId);
        if (movie == null || movie.getGenres().isEmpty()) return 0;
        Map<String, Double> userSums = sums.getOrDefault(userId, Map.of());
        Map<String, Integer> userCounts = counts.getOrDefault(userId, Map.of());
        return movie.getGenres().stream().mapToDouble(genre -> userSums.getOrDefault(genre, 0.0)
                / Math.max(1, userCounts.getOrDefault(genre, 0))).average().orElse(0) / 5.0;
    }

    private double bayesian(double sum, int count, double globalAverage) {
        return (sum + 5.0 * globalAverage) / (count + 5.0);
    }

    private double[] rankingMetrics(List<ScoredComparison> examples, boolean baseline) {
        List<ScoredComparison> ordered = new ArrayList<>(examples);
        ordered.sort(Comparator.comparingDouble((ScoredComparison example) ->
                baseline ? example.baselineScore() : example.hybridScore()).reversed());
        int relevant = (int) examples.stream().filter(ScoredComparison::relevant).count();
        int hits = (int) ordered.stream().limit(10).filter(ScoredComparison::relevant).count();
        return new double[]{hits / 10.0, relevant == 0 ? 0 : hits / (double) relevant};
    }

    private double clamp(double value, double minimum, double maximum) { return Math.max(minimum, Math.min(maximum, value)); }
    public Map<String, Object> getMetrics() { return metrics; }

    private static class FoldData {
        private final Map<Integer, Double> movieSums = new HashMap<>();
        private final Map<Integer, Integer> movieCounts = new HashMap<>();
        private final Map<Integer, Double> userSums = new HashMap<>();
        private final Map<Integer, Integer> userCounts = new HashMap<>();
        private final Map<Integer, Set<String>> userTags = new HashMap<>();
        private Map<Integer, Map<String, Double>> userGenreSums;
        private Map<Integer, Map<String, Integer>> userGenreCounts;
        private double globalAverage;
        private int maximumMovieCount;
    }

    private record ScoredComparison(boolean relevant, double baselineScore, double hybridScore) {}
}
