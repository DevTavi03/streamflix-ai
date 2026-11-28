package com.recopeli.entregable.service;

import com.recopeli.entregable.dto.RecommendationDto;
import com.recopeli.entregable.ml.DecisionTreeRecommender;
import com.recopeli.entregable.model.Movie;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class HybridRecommenderService {
    private final DataLoaderService data;
    private final ContentBasedService content;
    private final CollaborativeFilteringService collaborative;
    private final DecisionTreeRecommender tree;
    private final BaselineRecommenderService baseline;

    public HybridRecommenderService(DataLoaderService data, ContentBasedService content,
                                    CollaborativeFilteringService collaborative, DecisionTreeRecommender tree,
                                    BaselineRecommenderService baseline) {
        this.data = data;
        this.content = content;
        this.collaborative = collaborative;
        this.tree = tree;
        this.baseline = baseline;
    }

    public List<RecommendationDto> recommend(int userId, int limit) {
        Set<Integer> watched = data.getWatchedByUser().getOrDefault(userId, Set.of());
        Map<Integer, Double> collaborativeScores = collaborative.scores(userId);
        boolean coldStart = data.getRatingsByUser().getOrDefault(userId, List.of()).size() < 3;
        List<RecommendationDto> results = new ArrayList<>();
        for (Movie movie : data.getMovies().values()) {
            if (watched.contains(movie.getMovieId())) continue;
            double contentScore = content.score(userId, movie.getMovieId());
            double collaborativeScore = collaborativeScores.getOrDefault(movie.getMovieId(), 0.0);
            DecisionTreeRecommender.Prediction prediction = tree.predict(userId, movie.getMovieId());
            double score = coldStart
                    ? 0.60 * contentScore + 0.40 * prediction.probability()
                    : 0.38 * collaborativeScore + 0.34 * contentScore + 0.28 * prediction.probability();
            results.add(new RecommendationDto(movie.getMovieId(), movie.getTitle(), movie.getYear(),
                    List.copyOf(movie.getGenres()), score,
                    prediction.explanation() + (coldStart
                            ? " (cold start: géneros + árbol)"
                            : " (colaborativo + contenido + árbol)"),
                    BaselineRecommenderService.imdbUrl(movie), BaselineRecommenderService.tmdbUrl(movie)));
        }
        return tree.mergeSort(results).stream().limit(Math.max(0, limit)).toList();
    }

    public Map<String, Object> compare(int userId, int limit) {
        boolean coldStart = data.getRatingsByUser().getOrDefault(userId, List.of()).size() < 3;
        return Map.of("userId", userId, "mode", coldStart ? "Cold-Start por Géneros" : "Modelo Híbrido Activo",
                "hybrid", recommend(userId, limit), "baseline", baseline.recommend(userId, null, limit));
    }
}
