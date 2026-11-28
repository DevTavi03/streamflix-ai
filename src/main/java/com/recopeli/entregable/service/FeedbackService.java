package com.recopeli.entregable.service;

import com.recopeli.entregable.model.Feedback;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class FeedbackService {
    private final List<Feedback> feedback = new CopyOnWriteArrayList<>();

    public Feedback add(int score, String comment) {
        Feedback item = new Feedback(score, comment == null ? "" : comment.trim(), Instant.now());
        feedback.add(item);
        return item;
    }

    public List<Feedback> all() { return List.copyOf(feedback); }

    public Object summary() {
        double average = feedback.stream().mapToInt(Feedback::score).average().orElse(0);
        return java.util.Map.of("count", feedback.size(), "averageScore", average, "responses", all());
    }
}
