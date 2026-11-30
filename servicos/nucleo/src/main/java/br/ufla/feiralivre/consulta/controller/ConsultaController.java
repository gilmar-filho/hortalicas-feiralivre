package br.ufla.feiralivre.consulta.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import br.ufla.feiralivre.consulta.service.ProjecaoPedidoService;

/**
 * O lado de LEITURA, separado do {@code PedidoController} de propósito: são
 * dois modelos, dois caminhos e duas garantias. Escrever é forte e síncrono;
 * ler é eventual.
 */
@RestController
@RequestMapping("/api/consultas")
public class ConsultaController {
    private final ProjecaoPedidoService projecao;

    public ConsultaController(ProjecaoPedidoService projecao) { this.projecao = projecao; }

    @GetMapping("/pedidos")
    public List<Map<String, Object>> pedidos(@RequestParam(defaultValue = "1") long compradorId) {
        return projecao.pedidosDoComprador(compradorId);
    }
}
