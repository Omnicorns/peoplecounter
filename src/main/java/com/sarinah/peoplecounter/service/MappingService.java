package com.sarinah.peoplecounter.service;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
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
    private final ObjectProvider<NamedParameterJdbcTemplate> jdbcOsTicket;
    private final ObjectProvider<NamedParameterJdbcTemplate> jdbcSigma;
    private final String legal;

    public MappingService(@Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc,
                          @Qualifier("jdbcOsTicket") ObjectProvider<NamedParameterJdbcTemplate> jdbcOsTicket,
                          @Qualifier("jdbcSigma") ObjectProvider<NamedParameterJdbcTemplate> jdbcSigma,
                          @Value("${mapping.db.legal:legal_siap}") String dbLegal,
                          @Value("${mapping.legal.prefix:legal_}") String prefixLegal) {
        if (!dbLegal.matches("\\w+") || !prefixLegal.matches("\\w*"))
            throw new IllegalArgumentException("mapping.db.legal / mapping.legal.prefix tidak valid");
        this.jdbc = jdbc;
        this.jdbcOsTicket = jdbcOsTicket;
        this.jdbcSigma = jdbcSigma;
        this.legal = dbLegal + "." + prefixLegal;
    }

    /** sampai = inklusif dari sisi pemanggil; di SQL dipakai eksklusif (sampai + 1 hari). */
    public List<Map<String, Object>> ambil(MappingKatalog.Data d, LocalDate dari, LocalDate sampai,
                                           int page, int size) {
        LocalDate akhir = sampai == null ? null : sampai.plusDays(1);
        String sql = d.sql()
                .replace("#DARI#", dari == null ? "" : dari.toString())
                .replace("#SAMPAI#", akhir == null ? "" : akhir.toString())
                .replace("#L#", legal);
        boolean osticket = MappingKatalog.OT.equals(d.sumber());
        boolean sigma = MappingKatalog.SG.equals(d.sumber());
        NamedParameterJdbcTemplate db = osticket ? jdbcOsTicket.getIfAvailable()
                : sigma ? jdbcSigma.getIfAvailable() : jdbc;
        if (db == null) throw new IllegalStateException("Koneksi " + d.sumber()
                + " belum aktif (" + (sigma ? "sigma" : "osticket") + ".datasource.enabled)");
        String full = "SELECT * FROM (" + sql + ") x ORDER BY " + d.urut()
                + (osticket || sigma ? " LIMIT :size OFFSET :off" : " OFFSET :off ROWS FETCH NEXT :size ROWS ONLY");

        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("off", page * size)
                .addValue("size", size);
        if (dari != null && akhir != null) {
            p.addValue("dari", Timestamp.valueOf(dari.atStartOfDay()))
             .addValue("sampai", Timestamp.valueOf(akhir.atStartOfDay()))
             .addValue("dariUtc", Timestamp.valueOf(dari.atStartOfDay().minusHours(7)))
             .addValue("sampaiUtc", Timestamp.valueOf(akhir.atStartOfDay().minusHours(7)));
        }
        return db.queryForList(full, p);
    }
}
