package com.sarinah.peoplecounter.service;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Menjalankan query MappingKatalog ke SQL Server (SARINAH_ODOO / OPENQUERY ODOO). */
@Service
public class MappingService {

    private final NamedParameterJdbcTemplate jdbc;

    public MappingService(@Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** sampai = inklusif dari sisi pemanggil; di SQL dipakai eksklusif (sampai + 1 hari). */
    public List<Map<String, Object>> ambil(MappingKatalog.Data d, LocalDate dari, LocalDate sampai,
                                           int page, int size) {
        LocalDate akhir = sampai == null ? null : sampai.plusDays(1);
        String sql = d.sql()
                .replace("#DARI#", dari == null ? "" : dari.toString())
                .replace("#SAMPAI#", akhir == null ? "" : akhir.toString());
        String full = "SELECT * FROM (" + sql + ") x ORDER BY " + d.urut()
                + " OFFSET :off ROWS FETCH NEXT :size ROWS ONLY";

        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("off", page * size)
                .addValue("size", size);
        if (dari != null && akhir != null) {
            p.addValue("dari", Timestamp.valueOf(dari.atStartOfDay()))
             .addValue("sampai", Timestamp.valueOf(akhir.atStartOfDay()))
             .addValue("dariUtc", Timestamp.valueOf(dari.atStartOfDay().minusHours(7)))
             .addValue("sampaiUtc", Timestamp.valueOf(akhir.atStartOfDay().minusHours(7)));
        }
        return jdbc.queryForList(full, p);
    }
}
