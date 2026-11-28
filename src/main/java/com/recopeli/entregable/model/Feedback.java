package com.recopeli.entregable.model;

import java.time.Instant;

public record Feedback(int score, String comment, Instant createdAt) {}
