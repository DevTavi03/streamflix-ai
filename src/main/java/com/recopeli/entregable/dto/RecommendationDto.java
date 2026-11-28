package com.recopeli.entregable.dto;

import java.util.List;

public record RecommendationDto(int movieId, String title, int year, List<String> genres,
                                double score, String explanation, String imdbUrl, String tmdbUrl) {}
