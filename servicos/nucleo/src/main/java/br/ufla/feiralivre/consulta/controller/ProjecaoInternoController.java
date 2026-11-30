package br.ufla.feiralivre.consulta.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import br.ufla.feiralivre.consulta.service.ProjecaoPedidoService;

/**
 * O replay é ação de operação, não de usuário: fica atrás de {@code /interno},
 * que o gateway devolve 404 (ver {@code gateway/nginx.conf}). Quem reconstrói
 * a projeção está dentro da rede do Compose, com o serviço em mãos.
 */
@RestController
@RequestMapping("/interno/projecoes/pedidos")
public class ProjecaoInternoController {
    private final ProjecaoPedidoService projecao;

    public ProjecaoInternoController(ProjecaoPedidoService projecao) { this.projecao = projecao; }

    @PostMapping("/replay")
    public Map<String, Object> replay() {
        return projecao.reconstruir();
    }
}
