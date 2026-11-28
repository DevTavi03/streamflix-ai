package com.recopeli.entregable.service;

import com.opencsv.CSVReader;
import com.opencsv.CSVReaderBuilder;
import com.recopeli.entregable.model.Movie;
import com.recopeli.entregable.model.Rating;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.time.Instant;

@Service
public class DataLoaderService {
    private static final Logger log = LoggerFactory.getLogger(DataLoaderService.class);
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\((\\d{4})\\)\\s*$");
    private static final int CUTOFF_DETECTION = 150_001;
    private static final int RATING_LIMIT = 100_000;

    private final Map<Integer, Movie> movies = new LinkedHashMap<>();
    private final List<Rating> ratings = new ArrayList<>();
    private final Map<Integer, List<Rating>> ratingsByUser = new HashMap<>();
    private final Map<Integer, List<Rating>> ratingsByMovie = new HashMap<>();
    private final Map<Integer, Set<Integer>> watchedByUser = new HashMap<>();
    private final Map<Integer, Double> userAverages = new HashMap<>();
    private final Map<Integer, Map<String, Double>> userGenreAverages = new HashMap<>();
    private final Map<Integer, Set<String>> favoriteGenresByUser = new HashMap<>();
    private final Map<Integer, String> userNames = new LinkedHashMap<>();
    private final Map<String, Double> genreAverages = new LinkedHashMap<>();
    private final Map<String, Long> genreRatingCounts = new LinkedHashMap<>();
    private double globalAverage;
    private boolean ratingsLimited;
    private int nextUserId;

    @PostConstruct
    public void load() {
        long startedAt = System.nanoTime();
        loadMovies();
        loadLinks();
        loadTags();
        loadRatings();
        long csvLoadNanos = System.nanoTime() - startedAt;
        long statisticsStartedAt = System.nanoTime();
        calculateStatistics();
        nextUserId = ratingsByUser.keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        log.info("Loaded {} movies and {} ratings ({} users); ratingsLimited={}; csvLoadMs={}, statisticsMs={}",
                movies.size(), ratings.size(), ratingsByUser.size(), ratingsLimited,
                csvLoadNanos / 1_000_000, (System.nanoTime() - statisticsStartedAt) / 1_000_000);
    }

    private CSVReader openCsv(String path) throws IOException {
        return new CSVReaderBuilder(new InputStreamReader(
                new ClassPathResource("data/" + path).getInputStream(), StandardCharsets.UTF_8)).build();
    }

    private void loadMovies() {
        try (CSVReader reader = openCsv("movies.csv")) {
            reader.readNext();
            String[] row;
            while ((row = reader.readNext()) != null) {
                if (row.length < 3) continue;
                try {
                    int id = Integer.parseInt(row[0]);
                    Matcher matcher = YEAR_PATTERN.matcher(row[1]);
                    int year = matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
                    Set<String> genres = new LinkedHashSet<>();
                    for (String genre : row[2].split("\\|")) if (!genre.equals("(no genres listed)")) genres.add(genre);
                    movies.put(id, new Movie(id, row[1], genres, year));
                } catch (NumberFormatException exception) {
                    log.warn("Skipping malformed movie row with id '{}'", row[0]);
                }
            }
        } catch (IOException | com.opencsv.exceptions.CsvValidationException exception) {
            throw new IllegalStateException("Could not load data/movies.csv", exception);
        }
    }

    private void loadLinks() {
        try (CSVReader reader = openCsv("links.csv")) {
            reader.readNext();
            String[] row;
            while ((row = reader.readNext()) != null) {
                if (row.length < 3) continue;
                try {
                    Movie movie = movies.get(Integer.parseInt(row[0]));
                    if (movie != null) movie.setLinks(row[1].isBlank() ? null : row[1], row[2].isBlank() ? null : row[2]);
                } catch (NumberFormatException exception) {
                    log.warn("Skipping malformed links row with id '{}'", row[0]);
                }
            }
        } catch (IOException | com.opencsv.exceptions.CsvValidationException exception) {
            throw new IllegalStateException("Could not load data/links.csv", exception);
        }
    }

    private void loadTags() {
        try (CSVReader reader = openCsv("tags.csv")) {
            reader.readNext();
            String[] row;
            while ((row = reader.readNext()) != null) {
                if (row.length < 3) continue;
                try {
                    Movie movie = movies.get(Integer.parseInt(row[1]));
                    if (movie != null) movie.addTag(row[2]);
                } catch (NumberFormatException exception) {
                    log.warn("Skipping malformed tag row with movie id '{}'", row[1]);
                }
            }
        } catch (IOException | com.opencsv.exceptions.CsvValidationException exception) {
            throw new IllegalStateException("Could not load data/tags.csv", exception);
        }
    }

    private void loadRatings() {
        List<Rating> staged = new ArrayList<>();
        try (CSVReader reader = openCsv("ratings.csv")) {
            reader.readNext();
            String[] row;
            while ((row = reader.readNext()) != null) {
                if (row.length < 4) continue;
                try {
                    staged.add(new Rating(Integer.parseInt(row[0]), Integer.parseInt(row[1]),
                            Double.parseDouble(row[2]), Long.parseLong(row[3])));
                    if (staged.size() == CUTOFF_DETECTION) {
                        staged = new ArrayList<>(staged.subList(0, RATING_LIMIT));
                        ratingsLimited = true;
                        break;
                    }
                } catch (NumberFormatException exception) {
                    log.warn("Skipping malformed rating row");
                }
            }
        } catch (IOException | com.opencsv.exceptions.CsvValidationException exception) {
            throw new IllegalStateException("Could not load data/ratings.csv", exception);
        }
        ratings.addAll(staged);
        for (Rating rating : ratings) {
            Movie movie = movies.get(rating.movieId());
            if (movie == null) continue;
            movie.addRating(rating.rating());
            ratingsByUser.computeIfAbsent(rating.userId(), ignored -> new ArrayList<>()).add(rating);
            ratingsByMovie.computeIfAbsent(rating.movieId(), ignored -> new ArrayList<>()).add(rating);
            watchedByUser.computeIfAbsent(rating.userId(), ignored -> new LinkedHashSet<>()).add(rating.movieId());
        }
    }

    private void calculateStatistics() {
        if (ratings.isEmpty()) return;
        globalAverage = ratings.stream().mapToDouble(Rating::rating).average().orElse(0);
        Map<String, double[]> aggregates = new HashMap<>();
        for (Rating rating : ratings) {
            Movie movie = movies.get(rating.movieId());
            if (movie == null) continue;
            userAverages.merge(rating.userId(), rating.rating(), Double::sum);
            Map<String, Double> userGenres = userGenreAverages.computeIfAbsent(rating.userId(), ignored -> new HashMap<>());
            for (String genre : movie.getGenres()) {
                double[] aggregate = aggregates.computeIfAbsent(genre, ignored -> new double[2]);
                aggregate[0] += rating.rating();
                aggregate[1]++;
                userGenres.merge(genre, rating.rating(), Double::sum);
            }
        }
        userAverages.replaceAll((userId, sum) -> sum / ratingsByUser.get(userId).size());
        userGenreAverages.forEach((userId, averages) -> averages.replaceAll((genre, sum) -> {
            long count = ratingsByUser.get(userId).stream()
                    .filter(rating -> movies.get(rating.movieId()).getGenres().contains(genre)).count();
            return count == 0 ? 0 : sum / count;
        }));
        aggregates.forEach((genre, values) -> {
            genreAverages.put(genre, values[0] / values[1]);
            genreRatingCounts.put(genre, (long) values[1]);
        });
    }

    public Map<Integer, Movie> getMovies() { return movies; }
    public List<Rating> getRatings() { return ratings; }
    public Map<Integer, List<Rating>> getRatingsByUser() { return ratingsByUser; }
    public Map<Integer, List<Rating>> getRatingsByMovie() { return ratingsByMovie; }
    public Map<Integer, Set<Integer>> getWatchedByUser() { return watchedByUser; }
    public Map<Integer, Double> getUserAverages() { return userAverages; }
    public Map<Integer, Map<String, Double>> getUserGenreAverages() { return userGenreAverages; }
    public Map<String, Double> getGenreAverages() { return genreAverages; }
    public Map<String, Long> getGenreRatingCounts() { return genreRatingCounts; }
    public double getGlobalAverage() { return globalAverage; }
    public boolean isRatingsLimited() { return ratingsLimited; }
    public Map<Integer, Set<String>> getFavoriteGenresByUser() { return favoriteGenresByUser; }
    public Map<Integer, String> getUserNames() { return userNames; }

    public synchronized int registerUser(String name, Set<String> favoriteGenres, Map<Integer, Double> initialRatings) {
        int userId = nextUserId++;
        ratingsByUser.put(userId, new ArrayList<>());
        watchedByUser.put(userId, new LinkedHashSet<>());
        userNames.put(userId, name.trim());
        favoriteGenresByUser.put(userId, new LinkedHashSet<>(favoriteGenres));
        userGenreAverages.put(userId, new HashMap<>());
        initialRatings.forEach((movieId, rating) -> addOrUpdateRating(userId, movieId, rating));
        return userId;
    }

    public synchronized void addOrUpdateRating(int userId, int movieId, double value) {
        Movie movie = movies.get(movieId);
        if (movie == null) throw new IllegalArgumentException("Unknown movieId: " + movieId);
        List<Rating> userRatings = ratingsByUser.computeIfAbsent(userId, ignored -> new ArrayList<>());
        Rating previous = userRatings.stream().filter(rating -> rating.movieId() == movieId).findFirst().orElse(null);
        if (previous != null) {
            userRatings.remove(previous);
            ratings.remove(previous);
            movie.removeRating(previous.rating());
            List<Rating> movieRatings = ratingsByMovie.get(movieId);
            if (movieRatings != null) movieRatings.remove(previous);
        }
        Rating rating = new Rating(userId, movieId, value, Instant.now().getEpochSecond());
        userRatings.add(rating);
        ratings.add(rating);
        movie.addRating(value);
        ratingsByMovie.computeIfAbsent(movieId, ignored -> new ArrayList<>()).add(rating);
        watchedByUser.computeIfAbsent(userId, ignored -> new LinkedHashSet<>()).add(movieId);
        userAverages.put(userId, userRatings.stream().mapToDouble(Rating::rating).average().orElse(0));
        updateUserGenreAverages(userId, userRatings);
        globalAverage = ratings.stream().mapToDouble(Rating::rating).average().orElse(globalAverage);
    }

    private void updateUserGenreAverages(int userId, List<Rating> userRatings) {
        Map<String, double[]> sums = new HashMap<>();
        for (Rating rating : userRatings) {
            Movie ratedMovie = movies.get(rating.movieId());
            if (ratedMovie == null) continue;
            for (String genre : ratedMovie.getGenres()) {
                double[] aggregate = sums.computeIfAbsent(genre, ignored -> new double[2]);
                aggregate[0] += rating.rating();
                aggregate[1]++;
            }
        }
        Map<String, Double> averages = userGenreAverages.computeIfAbsent(userId, ignored -> new HashMap<>());
        averages.clear();
        sums.forEach((genre, aggregate) -> averages.put(genre, aggregate[0] / aggregate[1]));
    }

    public List<Map<String, Object>> getMostActiveUsers(int limit) {
        return ratingsByUser.entrySet().stream()
                .sorted(Map.Entry.<Integer, List<Rating>>comparingByValue(Comparator.comparingInt(List::size)).reversed())
                .limit(limit)
                .map(entry -> {
                    Map<String, Object> user = new LinkedHashMap<>();
                    user.put("userId", entry.getKey());
                    user.put("name", userNames.getOrDefault(entry.getKey(), "Usuario " + entry.getKey()));
                    user.put("ratingCount", entry.getValue().size());
                    user.put("averageRating", userAverages.getOrDefault(entry.getKey(), 0.0));
                    return user;
                })
                .collect(Collectors.toList());
    }

    public Map<String, Object> getStatistics() {
        return Map.of("movieCount", movies.size(), "ratingCount", ratings.size(), "userCount", ratingsByUser.size(),
                "globalAverage", globalAverage, "genreAverages", genreAverages,
                "genreRatingCounts", genreRatingCounts, "mostActiveUsers", getMostActiveUsers(10),
                "ratingsLimited", ratingsLimited);
    }
}
