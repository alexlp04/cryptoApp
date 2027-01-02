package com.bottrading.external.infrastructure.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.bottrading.external.application.TablaExterna;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Titular;
import com.bottrading.external.application.port.out.ExternalDataEnginePort.Valor;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository.ResumenSerie;
import com.bottrading.external.infrastructure.persistence.ExternalDataRepository.ResumenTitulares;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("schema")
class ExternalDataRepositoryTest {

    private static final LocalDate DIA = LocalDate.of(2026, 1, 10);

    @Autowired
    private JdbcTemplate jdbc;

    private ExternalDataRepository repositorio;

    @BeforeEach
    void crear() {
        repositorio = new ExternalDataRepository(jdbc);
    }

    private static Valor vix(double valor) {
        return new Valor("vix", "", DIA, valor);
    }

    private List<Double> versiones() {
        return jdbc.queryForList("SELECT valor FROM dato_externo ORDER BY visto_en", Double.class);
    }

    @Test
    @DisplayName("Guardar dos veces lo mismo, o con ruido de redondeo, no añade filas (#183)")
    void lo_mismo_no_se_repite() {
        assertEquals(1, repositorio.guardarValores(List.of(vix(0.1 + 0.2)), 1));
        assertEquals(0, repositorio.guardarValores(List.of(vix(0.1 + 0.2)), 2));
        assertEquals(0, repositorio.guardarValores(List.of(vix(0.3)), 3));

        assertEquals(1, versiones().size());
    }

    @Test
    @DisplayName("Un valor corregido añade otra versión, y volver al de antes, una tercera (#183)")
    void las_correcciones_se_conservan() {
        repositorio.guardarValores(List.of(vix(15)), 1);
        repositorio.guardarValores(List.of(vix(16)), 2);
        repositorio.guardarValores(List.of(vix(15)), 3);

        assertEquals(List.of(15.0, 16.0, 15.0), versiones());
    }

    @Test
    @DisplayName("Un mismo día repetido en una respuesta se queda con el último (#183)")
    void repetido_en_la_misma_respuesta() {
        repositorio.guardarValores(List.of(vix(1), vix(2)), 1);

        assertEquals(List.of(2.0), versiones());
    }

    @Test
    @DisplayName("El resumen enseña el último día; en el funding, el valor de BTC (#183)")
    void resumen_de_series() {
        repositorio.guardarValores(List.of(vix(15), new Valor("vix", "", DIA.plusDays(1), 17),
                new Valor("funding", "AAVE", DIA, 0.5), new Valor("funding", "BTC", DIA, 0.25)), 5);
        repositorio.guardarValores(List.of(new Valor("vix", "", DIA.plusDays(1), 18)), 9);

        assertEquals(List.of(
                new ResumenSerie("funding", DIA, 0.25, 2, Instant.ofEpochMilli(5)),
                new ResumenSerie("vix", DIA.plusDays(1), 18, 0, Instant.ofEpochMilli(9))),
                repositorio.resumenSeries());
    }

    @Test
    @DisplayName("El último día guardado va por serie y moneda (#192)")
    void ultimas_fechas() {
        repositorio.guardarValores(List.of(vix(15), new Valor("vix", "", DIA.plusDays(1), 17),
                new Valor("funding", "BTC", DIA.plusDays(3), 0.25), new Valor("funding", "SOL", DIA, 0.5)), 5);

        assertEquals(Map.of("vix", Map.of("", DIA.plusDays(1)),
                "funding", Map.of("BTC", DIA.plusDays(3), "SOL", DIA)), repositorio.ultimasFechas());
    }

    @Test
    @DisplayName("Un titular repetido se ignora; los emojis se conservan y lo largo se recorta a 500 (#183)")
    void titulares() {
        String conEmojis = "🚀".repeat(10) + "a".repeat(480);
        repositorio.guardarTitulares(List.of(new Titular("biz", "1", 100, conEmojis, 3),
                new Titular("biz", "2", 200, "b".repeat(10_000), 0)), 1);
        repositorio.guardarTitulares(List.of(new Titular("biz", "1", 100, "cambiado", 99)), 2);

        assertEquals(List.of(conEmojis, "b".repeat(500)),
                jdbc.queryForList("SELECT texto FROM titular ORDER BY id_origen", String.class));
        assertEquals(List.of(new ResumenTitulares("biz", 2, Instant.ofEpochMilli(200))),
                repositorio.resumenTitulares());
    }

    @Test
    @DisplayName("leer trae las series comunes y las de las monedas pedidas, con todas sus versiones (#192)")
    void leer_filtra_por_moneda() {
        repositorio.guardarValores(List.of(vix(15), new Valor("funding", "BTC", DIA, 0.25),
                new Valor("funding", "ETH", DIA, 0.5)), 5);
        repositorio.guardarValores(List.of(vix(16)), 9);

        TablaExterna tabla = repositorio.leer(List.of("BTCEUR"), null);

        assertEquals(Set.of("vix||2026-01-10|15.0|5", "vix||2026-01-10|16.0|9", "funding|BTC|2026-01-10|0.25|5"),
                filas(tabla));
        assertEquals(Map.of("nombre", tabla.nombre(), "moneda", tabla.moneda(), "fecha", tabla.fecha(), "valor",
                tabla.valor(), "visto_en", tabla.vistoEn()), tabla.comoPayload());
    }

    @Test
    @DisplayName("leer con fecha solo trae desde ese día (#192)")
    void leer_desde() {
        repositorio.guardarValores(List.of(vix(15), new Valor("vix", "", DIA.plusDays(1), 17)), 5);

        assertEquals(Set.of("vix||2026-01-11|17.0|5"), filas(repositorio.leer(List.of(), DIA.plusDays(1))));
    }

    private static Set<String> filas(TablaExterna t) {
        return IntStream.range(0, t.nombre().size())
                .mapToObj(i -> String.join("|", t.nombre().get(i), t.moneda().get(i), t.fecha().get(i),
                        String.valueOf(t.valor().get(i)), String.valueOf(t.vistoEn().get(i))))
                .collect(Collectors.toSet());
    }
}
