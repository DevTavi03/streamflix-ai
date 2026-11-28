package com.recopeli.entregable.dto;

public record TmdbDetailsDto(String posterPath, String backdropPath, String overview, Integer runtime) {
    public static TmdbDetailsDto empty() {
        return new TmdbDetailsDto(null, null, "", null);
    }
}
