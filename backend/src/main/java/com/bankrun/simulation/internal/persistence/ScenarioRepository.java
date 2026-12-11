package com.bankrun.simulation.internal.persistence;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Rows of {@code scenario}; append-only. */
@Repository
public class ScenarioRepository {

    public record Row(long id, String code, String name, String description, boolean builtIn, String params,
                      String paramsSha256) {}

    private static final String COLUMNS =
            "id, code, name, description, built_in, params::text AS params, params_sha256";

    private final JdbcClient jdbc;

    ScenarioRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertBuiltInIfAbsent(String code, String name, String description, String params, String sha256) {
        jdbc.sql("INSERT INTO scenario (code, name, description, built_in, params, params_sha256) "
                        + "VALUES (?, ?, ?, true, CAST(? AS jsonb), ?) ON CONFLICT (code, params_sha256) DO NOTHING")
                .params(code, name, description, params, sha256)
                .update();
    }

    public long insertCustom(String name, String description, String params, String sha256) {
        return jdbc.sql("INSERT INTO scenario (name, description, built_in, params, params_sha256) "
                        + "VALUES (?, ?, false, CAST(? AS jsonb), ?) RETURNING id")
                .params(name, description, params, sha256)
                .query(Long.class)
                .single();
    }

    public Optional<Row> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM scenario WHERE id = ?")
                .param(id)
                .query(Row.class)
                .optional();
    }

    /** Newest version of each built-in (by code), then custom scenarios by id. */
    public List<Row> list() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM scenario s WHERE NOT built_in "
                        + "OR id = (SELECT max(id) FROM scenario b WHERE b.code = s.code) "
                        + "ORDER BY built_in DESC, code, id")
                .query(Row.class)
                .list();
    }
}
