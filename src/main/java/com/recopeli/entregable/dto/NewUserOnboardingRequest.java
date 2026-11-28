package com.recopeli.entregable.dto;

import java.util.List;
import java.util.Map;

public record NewUserOnboardingRequest(String name, List<String> favoriteGenres,
                                       Map<Integer, Double> initialRatings) {}
