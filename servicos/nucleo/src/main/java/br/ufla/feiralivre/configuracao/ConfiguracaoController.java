package br.ufla.feiralivre.configuracao;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * As feature flags que a tela precisa conhecer (D8).
 *
 * <p>O valor vem do SERVIDOR, e não de uma variável embutida no build do
 * frontend. É isso que faz dela uma chave de emergência: o gateway serve um
 * bundle estático, então uma flag compilada no JavaScript exigiria rebuild e
 * novo deploy para ser virada — exatamente o que não se tem às seis da manhã,
 * com a feira aberta e o broker fora do ar.
 *
 * <p>Só flags de LEITURA e sem dado sensível: esta rota é pública, como todo
 * o resto de {@code /api}.
 */
@RestController
@RequestMapping("/api/configuracao")
public class ConfiguracaoController {

    private final boolean leituraPelaProjecao;

    public ConfiguracaoController(
            @Value("${flags.leitura-pela-projecao:true}") boolean leituraPelaProjecao) {
        this.leituraPelaProjecao = leituraPelaProjecao;
    }

    @GetMapping
    public Map<String, Object> flags() {
        return Map.of("leituraPelaProjecao", leituraPelaProjecao);
    }
}
