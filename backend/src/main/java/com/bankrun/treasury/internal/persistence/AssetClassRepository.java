package com.bankrun.treasury.internal.persistence;

import com.bankrun.ledger.AccountType;
import com.bankrun.treasury.internal.AssetClass;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Read-only JdbcClient access to {@code asset_class}. */
@Repository
public class AssetClassRepository {

    private final JdbcClient jdbc;

    AssetClassRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<AssetClass> findAll() {
        return jdbc.sql("""
                        SELECT code, account_type, haircut, fire_sale_discount, cb_haircut, liquidation_hours,
                               waterfall_rank
                        FROM asset_class ORDER BY waterfall_rank""")
                .query((rs, n) -> new AssetClass(
                        rs.getString("code"),
                        AccountType.valueOf(rs.getString("account_type")),
                        rs.getBigDecimal("haircut"),
                        rs.getBigDecimal("fire_sale_discount"),
                        rs.getBigDecimal("cb_haircut"),
                        rs.getInt("liquidation_hours"),
                        rs.getInt("waterfall_rank")))
                .list();
    }
}
