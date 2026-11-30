package br.ufla.feiralivre.producao.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import br.ufla.feiralivre.producao.service.ProducaoService;

@RestController
@RequestMapping("/api/produtos")
public class ProducaoController {
    private final ProducaoService service;
    public ProducaoController(ProducaoService service) { this.service = service; }
    @GetMapping public List<Map<String, Object>> listar(@RequestParam(defaultValue = "") String busca, @RequestParam(required = false) Long usuarioId) { return service.listar(busca, usuarioId); }
    @PostMapping public Map<String, Object> criar(@RequestBody Map<String, Object> dados) { return service.criar(dados); }
    @PutMapping("/{produtoId}") public Map<String, Object> editar(@PathVariable long produtoId, @RequestBody Map<String, Object> dados) { return service.editar(produtoId, dados); }
    @PatchMapping("/{produtoId}/desativar") public void desativar(@PathVariable long produtoId) { service.desativar(produtoId); }
    @PostMapping("/{produtoId}/lotes") public Map<String, Object> criarLote(@PathVariable long produtoId, @RequestBody Map<String, Object> dados) { return service.criarLote(produtoId, dados); }
    // As DUAS variaveis do template sao ligadas, com o nome explicito.
    // Antes o produtoId da URL era ignorado, e PUT /produtos/5/lotes/99
    // atualizava o lote 99 mesmo que ele fosse do produto 2 -- a URL dizia uma
    // coisa e o efeito era outra. O nome explicito tambem importa: sem ele a
    // ligacao depende de o codigo ter sido compilado com -parameters, o que o
    // plugin do Spring Boot faz hoje e outro build pode nao fazer.
    @PutMapping("/{produtoId}/lotes/{loteId}") public Map<String, Object> atualizarLote(@PathVariable("produtoId") long produtoId, @PathVariable("loteId") long loteId, @RequestBody Map<String, Object> dados) { return service.atualizarLote(produtoId, loteId, dados); }
    @GetMapping("/reservas") public List<Map<String, Object>> reservas(@RequestParam(required = false) List<Long> pedidoIds) { return service.reservasDosPedidos(pedidoIds); }
}
