package br.ufla.feiralivre.pedido.service;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import br.ufla.feiralivre.faturamento.service.FaturamentoService;
import br.ufla.feiralivre.mensageria.OutboxRepository;
import br.ufla.feiralivre.pedido.cliente.EntregaCliente;
import br.ufla.feiralivre.pedido.cliente.ProducaoCliente;
import br.ufla.feiralivre.pedido.cliente.ProdutoResumo;
import br.ufla.feiralivre.pedido.dto.CriarPedidoRequest;
import br.ufla.feiralivre.pedido.repository.PedidoRepository;

/**
 * Nenhuma transação local fica aberta durante uma chamada remota: no SQLite
 * ela seguraria o lock do banco do núcleo enquanto o outro serviço responde.
 */
@Service
public class PedidoService {
    public static final String EVENTO_PEDIDO_CRIADO = "PedidoCriado";
    public static final String EVENTO_PEDIDO_STATUS_ALTERADO = "PedidoStatusAlterado";
    private static final List<String> STATUS = List.of("PENDENTE", "CONFIRMADO", "SEPARADO", "PRONTO", "ENTREGUE", "CANCELADO");
    private final PedidoRepository repository;
    private final ProducaoCliente producao;
    private final EntregaCliente entrega;
    private final FaturamentoService faturamento;
    private final OutboxRepository outbox;
    private final TransactionTemplate transacao;

    public PedidoService(PedidoRepository repository, ProducaoCliente producao, EntregaCliente entrega, FaturamentoService faturamento, OutboxRepository outbox, TransactionTemplate transacao) { this.repository = repository; this.producao = producao; this.entrega = entrega; this.faturamento = faturamento; this.outbox = outbox; this.transacao = transacao; }
    public List<Map<String,Object>> listar(long compradorId) { return repository.listar(compradorId); }
    public List<Map<String,Object>> recebidos(long vendedorId) { return repository.recebidos(vendedorId); }

    public Map<String,Object> criar(CriarPedidoRequest request) {
        if (request.horarioRetiradaId() == null || !dataValida(request.dataRetirada())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe a janela e a data de retirada");
        long compradorId = request.compradorOuPadrao();
        ProdutoResumo produto = producao.produto(request.produtoId());
        entrega.verificarDisponibilidade(request.horarioRetiradaId(), request.dataRetirada(), compradorId, produto.vendedorId());
        // Id reservado e confirmado antes de sair para a rede: com rollback o
        // SQLite reusaria o id, e uma reserva órfã passaria ao próximo pedido.
        long pedidoId = transacao.execute(tx -> repository.proximoId());
        boolean estoqueReservado = false;
        boolean atendimentoReservado = false;
        try {
            producao.reservarEstoque(pedidoId, request.produtoId(), request.quantidade(), request.dataRetirada());
            estoqueReservado = true;
            entrega.reservarAtendimento(pedidoId, compradorId, produto.vendedorId(), request.horarioRetiradaId(), request.dataRetirada());
            atendimentoReservado = true;
            double total = produto.preco() * request.quantidade();
            // O evento PedidoCriado entra no outbox na MESMA transação do
            // pedido, do item e da fatura (D6 sobre o outbox do D4). Não é
            // detalhe: se o evento saísse depois do commit, uma queda entre os
            // dois deixaria a projeção sem um pedido que existe — e nada no
            // sistema voltaria para consertar. Falha aqui desfaz os quatro.
            transacao.executeWithoutResult(tx -> {
                repository.criar(pedidoId, compradorId, total);
                repository.criarItem(pedidoId, request.produtoId(), produto.nome(), produto.vendedorId(), request.quantidade(), produto.preco(), total);
                long faturaId = faturamento.criarFatura(pedidoId, total);
                outbox.publicar(EVENTO_PEDIDO_CRIADO, pedidoId,
                    dadosDoPedidoCriado(pedidoId, compradorId, produto, request, total, faturaId));
            });
        } catch (RuntimeException falha) {
            if (atendimentoReservado) compensar("atendimento", () -> entrega.liberarAtendimento(pedidoId), falha);
            if (estoqueReservado) compensar("estoque", () -> producao.devolverEstoque(pedidoId), falha);
            throw falha;
        }
        return repository.buscar(pedidoId);
    }

    public Map<String,Object> atualizarStatus(long pedidoId, String status, long vendedorId) {
        if (!STATUS.contains(status)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Status inválido");
        Map<String,Object> pedido = repository.pedidoComStatusParaVendedor(pedidoId, vendedorId);
        String anterior = String.valueOf(pedido.get("status"));
        if ("CANCELADO".equals(anterior)) {
            if ("CANCELADO".equals(status)) return repository.buscar(pedidoId);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Pedido cancelado não pode mudar de status");
        }
        long faturaId = ((Number) repository.faturaDoPedido(pedidoId).get("id")).longValue();
        if ("CANCELADO".equals(status)) {
            producao.devolverEstoque(pedidoId);
            entrega.liberarAtendimento(pedidoId);
        }
        transacao.executeWithoutResult(tx -> {
            repository.atualizarStatus(pedidoId, status);
            repository.atualizarFatura(faturaId, status);
            outbox.publicar(EVENTO_PEDIDO_STATUS_ALTERADO, pedidoId, Map.of(
                "pedidoId", pedidoId,
                "status", status,
                "faturaStatus", status));
        });
        return repository.buscar(pedidoId);
    }

    /**
     * O payload do PedidoCriado carrega TUDO que a tela de pedidos mostra,
     * inclusive o nome do produto e o nome do comprador. Carregar só os ids
     * economizaria bytes e obrigaria a projeção a fazer join na leitura — que
     * é exatamente o custo que o read model existe para remover.
     */
    private Map<String, Object> dadosDoPedidoCriado(long pedidoId, long compradorId, ProdutoResumo produto,
            CriarPedidoRequest request, double total, long faturaId) {
        Map<String, Object> pedido = repository.buscar(pedidoId);
        Map<String, Object> dados = new LinkedHashMap<>();
        dados.put("pedidoId", pedidoId);
        dados.put("compradorId", compradorId);
        dados.put("compradorNome", repository.nomeDoComprador(compradorId));
        dados.put("vendedorId", produto.vendedorId());
        dados.put("produtoId", request.produtoId());
        dados.put("produtos", produto.nome());
        dados.put("quantidade", request.quantidade());
        dados.put("precoUnitario", produto.preco());
        dados.put("valorTotal", total);
        dados.put("status", pedido.get("status"));
        dados.put("dataPedido", pedido.get("data_pedido"));
        dados.put("dataRetirada", request.dataRetirada());
        dados.put("faturaId", faturaId);
        dados.put("faturaValor", total);
        dados.put("faturaStatus", "PENDENTE");
        return dados;
    }

    private static boolean dataValida(String data) {
        try { LocalDate.parse(data); return true; } catch (RuntimeException e) { return false; }
    }

    private static void compensar(String etapa, Runnable acao, RuntimeException falha) {
        try { acao.run(); }
        catch (RuntimeException compensacao) {
            falha.addSuppressed(new IllegalStateException("Falha ao compensar " + etapa, compensacao));
        }
    }
}
