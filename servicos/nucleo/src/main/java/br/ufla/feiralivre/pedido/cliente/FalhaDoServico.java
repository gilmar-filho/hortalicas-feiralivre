package br.ufla.feiralivre.pedido.cliente;

/**
 * Falha do serviço remoto — 5xx, resposta ilegível, conexão derrubada.
 *
 * <p>Existe para separar, <b>pelo TIPO</b>, duas coisas que antes eram a mesma
 * {@code ResponseStatusException}: a resposta de negócio que diz não (409
 * "Estoque insuficiente") e o serviço que está doente (500, timeout, conexão
 * recusada).
 *
 * <p>A separação é o que torna o circuit breaker utilizável. Se um 409 contasse
 * como falha, uma feira cheia — em que muitos pedidos recebem "janela de
 * retirada cheia" — abriria o circuito e derrubaria a Entrega para quem ainda
 * tinha vaga. O breaker conta {@code FalhaDoServico} e ignora
 * {@code ResponseStatusException}, e isso está declarado em
 * {@code application.properties}, não escondido num predicado.
 */
public class FalhaDoServico extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String servico;

    public FalhaDoServico(String servico, String mensagem) {
        super(mensagem);
        this.servico = servico;
    }

    public FalhaDoServico(String servico, String mensagem, Throwable causa) {
        super(mensagem, causa);
        this.servico = servico;
    }

    public String servico() {
        return servico;
    }
}
