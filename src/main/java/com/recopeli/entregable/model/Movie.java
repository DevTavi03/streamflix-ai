package com.recopeli.entregable.model;

import java.util.LinkedHashSet;
import java.util.Set;

public class Movie {
    private final int movieId;
    private final String title;
    private final Set<String> genres;
    private final int year;
    private String imdbId;
    private String tmdbId;
    private final Set<String> tags = new LinkedHashSet<>();
    private double ratingSum;
    private int ratingCount;

    public Movie(int movieId, String title, Set<String> genres, int year) {
        this.movieId = movieId;
        this.title = title;
        this.genres = new LinkedHashSet<>(genres);
        this.year = year;
    }

    public int getMovieId() { return movieId; }
    public String getTitle() { return title; }
    public Set<String> getGenres() { return genres; }
    public int getYear() { return year; }
    public String getImdbId() { return imdbId; }
    public String getTmdbId() { return tmdbId; }
    public Set<String> getTags() { return tags; }
    public double getAverageRating() { return ratingCount == 0 ? 0.0 : ratingSum / ratingCount; }
    public int getRatingCount() { return ratingCount; }
    public void setLinks(String imdbId, String tmdbId) {
        this.imdbId = normalizeImdbId(imdbId);
        this.tmdbId = tmdbId;
    }

    private String normalizeImdbId(String value) {
        if (value == null || value.isBlank()) return null;
        String digits = value.trim().replaceFirst("(?i)^tt", "");
        if (!digits.matches("\\d+")) return null;
        return "tt" + "0".repeat(Math.max(0, 7 - digits.length())) + digits;
    }
    public void addTag(String tag) { if (tag != null && !tag.isBlank()) tags.add(tag.toLowerCase()); }
    public void addRating(double rating) { ratingSum += rating; ratingCount++; }
    public void removeRating(double rating) { ratingSum -= rating; ratingCount = Math.max(0, ratingCount - 1); }
}
