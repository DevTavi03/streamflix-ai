package com.recopeli.entregable.service;

import com.recopeli.entregable.dto.RecommendationDto;
import com.recopeli.entregable.model.Movie;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Service
public class BaselineRecommenderService {
    private static final double PRIOR_STRENGTH = 5.0;
    private final DataLoaderService data;

    public BaselineRecommenderService(DataLoaderService data) { this.data = data; }

    public List<RecommendationDto> recommend(int userId, String genre, int limit) {
        Set<Integer> watched = data.getWatchedByUser().getOrDefault(userId, Set.of());
        List<RecommendationDto> results = new ArrayList<>();
        for (Movie movie : data.getMovies().values()) {
            if (watched.contains(movie.getMovieId()) || (genre != null && !genre.isBlank() && !movie.getGenres().contains(genre))) continue;
            double bayesian = (movie.getRatingCount() * movie.getAverageRating()
                    + PRIOR_STRENGTH * data.getGlobalAverage()) / (movie.getRatingCount() + PRIOR_STRENGTH);
            results.add(new RecommendationDto(movie.getMovieId(), movie.getTitle(), movie.getYear(),
                    List.copyOf(movie.getGenres()), bayesian / 5.0, "Popularidad global con promedio bayesiano",
                    imdbUrl(movie), tmdbUrl(movie)));
        }
        results.sort(Comparator.comparingDouble(RecommendationDto::score).reversed());
        return results.stream().limit(Math.max(0, limit)).toList();
    }

    static String imdbUrl(Movie movie) { return movie.getImdbId() == null ? null : "https://www.imdb.com/title/" + movie.getImdbId() + "/"; }
    static String tmdbUrl(Movie movie) { return movie.getTmdbId() == null ? null : "https://www.themoviedb.org/movie/" + movie.getTmdbId(); }
}
