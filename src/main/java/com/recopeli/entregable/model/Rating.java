package com.recopeli.entregable.model;

public record Rating(int userId, int movieId, double rating, long timestamp) {}
