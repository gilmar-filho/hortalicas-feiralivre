package br.ufla.feiralivre.configuracao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * O D8 do lado do código: a feature flag que a tela consulta e o que a API
 * devolve sobre um usuário.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class OperacaoIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    /**
     * A flag vem do SERVIDOR, não de uma variável embutida no build do
     * frontend. É isso que faz dela chave de emergência: o gateway serve um
     * bundle estático, e uma flag compilada no JavaScript exigiria rebuild e
     * deploy novo para ser virada — o que não se tem às seis da manhã com a
     * feira aberta.
     */
    @Test
    public void aFlagDeLeituraEhServidaPelaApi() {
        ResponseEntity<Map> resposta = restTemplate.getForEntity("/api/configuracao", Map.class);

        assertEquals(HttpStatus.OK, resposta.getStatusCode());
        assertTrue(resposta.getBody().containsKey("leituraPelaProjecao"));
        assertEquals(Boolean.TRUE, resposta.getBody().get("leituraPelaProjecao"),
            "o padrão é ler pela projeção do D6; a flag existe para desligá-la");
    }

    /**
     * {@code UsuarioRepository.buscar} fazia {@code SELECT *}, e a coluna
     * {@code senha} ia junto: a API devolvia a senha em texto puro para quem
     * soubesse um id. Este teste existe para que o asterisco não volte — e
     * para que uma coluna sensível acrescentada ao schema amanhã não vaze de
     * graça.
     */
    @Test
    public void aApiNaoDevolveASenhaDoUsuario() {
        ResponseEntity<Map> criado = restTemplate.postForEntity("/api/usuario", Map.of(
            "nome", "Teste do D8",
            "email", "d8-" + System.nanoTime() + "@teste.local",
            "senha", "umaSenhaQueNaoPodeVoltar"), Map.class);
        assertEquals(HttpStatus.OK, criado.getStatusCode());
        long id = ((Number) criado.getBody().get("id")).longValue();

        assertFalse(criado.getBody().containsKey("senha"), "a criação não pode devolver a senha");
        assertFalse(criado.getBody().toString().contains("umaSenhaQueNaoPodeVoltar"));

        ResponseEntity<Map> atual = restTemplate.getForEntity("/api/usuario/atual?usuarioId=" + id, Map.class);
        assertFalse(atual.getBody().containsKey("senha"), "a leitura também não");
        assertFalse(atual.getBody().toString().contains("umaSenhaQueNaoPodeVoltar"));
        assertEquals("Teste do D8", atual.getBody().get("nome"), "o resto da resposta continua igual");
    }
}
