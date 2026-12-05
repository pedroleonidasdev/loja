package com.pdvgenerico.service;

import com.pdvgenerico.dto.EditarDataHoraRequest;
import com.pdvgenerico.dto.EditarFormaPagamentoRequest;
import com.pdvgenerico.dto.VendaRequest;
import com.pdvgenerico.dto.VendaRetroativaRequest;
import com.pdvgenerico.exception.BusinessException;
import com.pdvgenerico.exception.ResourceNotFoundException;
import com.pdvgenerico.model.*;
import com.pdvgenerico.repository.ProdutoRepository;
import com.pdvgenerico.repository.UsuarioRepository;
import com.pdvgenerico.repository.VendaRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class VendaService {

    private final VendaRepository vendaRepository;
    private final ProdutoRepository produtoRepository;
    private final UsuarioRepository usuarioRepository;
    private final PasswordEncoder passwordEncoder;
    private final NotificacaoService notificacaoService;

    private static final BigDecimal CEM = BigDecimal.valueOf(100);

    // A notificação push tem pouco espaço: mostra os primeiros produtos até
    // esse limite de caracteres e resume o resto como "e mais N itens".
    private static final int MAX_CHARS_ITENS_NOTIFICACAO = 110;
    private static final int MAX_CHARS_NOME_PRODUTO_NOTIFICACAO = 40;

    /** Ex.: "2x Terço, 1x Bíblia e mais 3 itens" — usado no texto da notificação de venda. */
    private String resumirItens(List<ItemVenda> itens) {
        StringBuilder resumo = new StringBuilder();
        int mostrados = 0;
        for (ItemVenda item : itens) {
            String nome = item.getProduto().getNome().trim();
            if (nome.length() > MAX_CHARS_NOME_PRODUTO_NOTIFICACAO) {
                nome = nome.substring(0, MAX_CHARS_NOME_PRODUTO_NOTIFICACAO - 1).trim() + "…";
            }
            String trecho = item.getQuantidade() + "x " + nome;
            // o primeiro produto sempre aparece; os demais só se couberem
            if (mostrados > 0 && resumo.length() + 2 + trecho.length() > MAX_CHARS_ITENS_NOTIFICACAO) {
                break;
            }
            if (mostrados > 0) {
                resumo.append(", ");
            }
            resumo.append(trecho);
            mostrados++;
        }
        int restantes = itens.size() - mostrados;
        if (restantes > 0) {
            resumo.append(" e mais ").append(restantes).append(restantes == 1 ? " item" : " itens");
        }
        return resumo.toString();
    }

    @Transactional
    public Venda registrarVenda(VendaRequest request, Usuario usuarioLogado) {
        // grava sempre em UTC "cru", independente do fuso da máquina/servidor que roda o
        // backend — o frontend converte isso para o fuso de Brasília na hora de exibir.
        // Se usássemos LocalDateTime.now() puro, o valor mudaria de significado conforme
        // o fuso do host (ex: máquina local em Brasília vs. servidor em UTC no Render).
        return registrar(request, usuarioLogado, LocalDateTime.now(ZoneOffset.UTC), true);
    }

    /**
     * Registra uma venda que já aconteceu mas não foi lançada na hora (ex.: feita
     * depois que o caixa foi fechado). Só ADMIN (garantido no controller). Faz tudo
     * que uma venda normal faz — baixa de estoque, pagamentos, desconto — mas grava a
     * data/hora informada e atribui a venda ao vendedor escolhido (ou ao próprio ADMIN).
     * Não dispara notificação push, já que não é uma venda acontecendo agora.
     */
    @Transactional
    public Venda registrarVendaRetroativa(VendaRetroativaRequest request, Usuario adminLogado) {
        // pequena tolerância para diferença de relógio entre o navegador e o servidor
        if (request.dataHora().isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5))) {
            throw new BusinessException("A data e hora da venda não pode estar no futuro.");
        }

        // só ADMIN escolhe o vendedor; quem não é ADMIN (liberado no controller) lança
        // sempre no próprio nome, mesmo que o pedido venha com outro usuarioId
        Usuario vendedor = adminLogado;
        if (request.usuarioId() != null && adminLogado.getPerfil() == Perfil.ADMIN) {
            vendedor = usuarioRepository.findById(request.usuarioId())
                    .orElseThrow(() -> new BusinessException("Vendedor não encontrado."));
        }

        return registrar(request.paraVendaRequest(), vendedor, request.dataHora(), false);
    }

    private Venda registrar(VendaRequest request, Usuario usuarioLogado, LocalDateTime dataHora, boolean notificar) {
        // Trava os produtos da venda antes de conferir/baixar o estoque (veja ProdutoRepository).
        java.util.Set<Long> idsProdutos = new java.util.TreeSet<>();
        for (VendaRequest.ItemVendaRequest itemReq : request.itens()) {
            if (itemReq.produtoId() != null) {
                idsProdutos.add(itemReq.produtoId());
            }
        }
        if (!idsProdutos.isEmpty()) {
            produtoRepository.bloquearParaAtualizacao(idsProdutos);
        }

        List<ItemVenda> itens = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO;

        Venda venda = Venda.builder()
                .usuario(usuarioLogado)
                .dataHora(dataHora)
                .formaPagamento(request.formaPagamento() == null ? FormaPagamento.MULTIPLO : request.formaPagamento())
                .total(BigDecimal.ZERO)
                .build();

        for (VendaRequest.ItemVendaRequest itemReq : request.itens()) {
            Produto produto = produtoRepository.findById(itemReq.produtoId())
                    .orElseThrow(() -> new ResourceNotFoundException("Produto não encontrado: id " + itemReq.produtoId()));

            if (produto.getQuantidadeEstoque() < itemReq.quantidade()) {
                throw new BusinessException("Estoque insuficiente para o produto: " + produto.getNome());
            }

            produto.setQuantidadeEstoque(produto.getQuantidadeEstoque() - itemReq.quantidade());
            produtoRepository.save(produto);

            BigDecimal subtotalItem = produto.getPrecoVenda().multiply(BigDecimal.valueOf(itemReq.quantidade()));
            subtotal = subtotal.add(subtotalItem);

            ItemVenda item = ItemVenda.builder()
                    .venda(venda)
                    .produto(produto)
                    .quantidade(itemReq.quantidade())
                    .precoUnitario(produto.getPrecoVenda())
                    .subtotal(subtotalItem)
                    .build();

            itens.add(item);
        }

        // Desconto: percentual e valor em dinheiro se somam — dá pra usar os dois
        // juntos (ex: 10% de desconto + tirar mais R$ 2 pra fechar redondo).
        BigDecimal percentualDesconto = request.percentualDesconto() != null
                ? request.percentualDesconto()
                : BigDecimal.ZERO;
        BigDecimal valorDescontoInformado = request.valorDescontoInformado() != null
                ? request.valorDescontoInformado()
                : BigDecimal.ZERO;

        BigDecimal valorDescontoPercentual = subtotal
                .multiply(percentualDesconto)
                .divide(CEM, 2, RoundingMode.HALF_UP);

        // nunca deixa o total ficar negativo, mesmo somando os dois descontos
        BigDecimal valorDesconto = valorDescontoPercentual.add(valorDescontoInformado).min(subtotal);

        BigDecimal total = subtotal.subtract(valorDesconto);

        venda.setItens(itens);
        venda.setSubtotal(subtotal);
        venda.setPercentualDesconto(percentualDesconto);
        venda.setValorDesconto(valorDesconto);
        venda.setTotal(total);

        List<com.pdvgenerico.dto.PagamentoVendaRequest> pagamentosRequest = request.pagamentos();
        if (pagamentosRequest == null || pagamentosRequest.isEmpty()) {
            if (request.formaPagamento() == null || request.formaPagamento() == FormaPagamento.MULTIPLO) {
                throw new BusinessException("Informe pelo menos uma forma de pagamento.");
            }
            pagamentosRequest = List.of(new com.pdvgenerico.dto.PagamentoVendaRequest(request.formaPagamento(), total));
        }

        BigDecimal totalPago = BigDecimal.ZERO;
        List<PagamentoVenda> pagamentos = new ArrayList<>();
        for (var pagamentoReq : pagamentosRequest) {
            if (pagamentoReq.formaPagamento() == null || pagamentoReq.formaPagamento() == FormaPagamento.MULTIPLO) {
                throw new BusinessException("Forma de pagamento inválida.");
            }
            if (pagamentoReq.valor() == null || pagamentoReq.valor().signum() <= 0) {
                throw new BusinessException("Cada pagamento deve ter valor maior que zero.");
            }
            BigDecimal valor = pagamentoReq.valor().setScale(2, RoundingMode.HALF_UP);
            totalPago = totalPago.add(valor);
            pagamentos.add(PagamentoVenda.builder()
                    .venda(venda)
                    .formaPagamento(pagamentoReq.formaPagamento())
                    .valor(valor)
                    .build());
        }

        totalPago = totalPago.setScale(2, RoundingMode.HALF_UP);
        BigDecimal totalVenda = total.setScale(2, RoundingMode.HALF_UP);
        if (totalPago.compareTo(totalVenda) != 0) {
            throw new BusinessException("A soma dos pagamentos deve ser exatamente " + totalVenda + ".");
        }

        venda.setFormaPagamento(pagamentos.size() == 1
                ? pagamentos.get(0).getFormaPagamento()
                : FormaPagamento.MULTIPLO);
        venda.setPagamentos(pagamentos);

        Venda vendaSalva = vendaRepository.save(venda);

        if (notificar) {
            notificacaoService.notificarAdmins(
                    "💰 Nova venda · " + formatarReais(totalVenda),
                    "👤 " + usuarioLogado.getNome() + " · " + descreverPagamentos(pagamentos) + "\n🛍️ " + resumirItens(itens),
                    "/vendas",
                    null // notifica todo ADMIN, inclusive quem fez a acao
            );
        }

        return vendaSalva;
    }

    /** 45.5 -> "R$ 45,50" (formato brasileiro, sem depender do idioma do servidor). */
    private static String formatarReais(BigDecimal valor) {
        String[] partes = valor.setScale(2, RoundingMode.HALF_UP).toPlainString().split("\\.");
        String inteiro = partes[0].replaceAll("\\B(?=(\\d{3})+(?!\\d))", ".");
        return "R$ " + inteiro + "," + partes[1];
    }

    private static String nomeForma(FormaPagamento forma) {
        return switch (forma) {
            case PIX -> "PIX";
            case DINHEIRO -> "Dinheiro";
            case CARTAO_CREDITO -> "Cartão de crédito";
            case CARTAO_DEBITO -> "Cartão de débito";
            case CHEQUE -> "Cheque";
            case BOLETO -> "Boleto";
            case MULTIPLO -> "Várias formas";
        };
    }

    /** "PIX" ou, com pagamento dividido, "PIX R$ 20,00 + Dinheiro R$ 25,50". */
    private static String descreverPagamentos(List<PagamentoVenda> pagamentos) {
        if (pagamentos.size() == 1) {
            return nomeForma(pagamentos.get(0).getFormaPagamento());
        }
        return pagamentos.stream()
                .map(p -> nomeForma(p.getFormaPagamento()) + " " + formatarReais(p.getValor()))
                .collect(java.util.stream.Collectors.joining(" + "));
    }

    public List<Venda> listarTodas() {
        return vendaRepository.findAllByOrderByDataHoraDesc();
    }

    public Venda buscarPorId(Long id) {
        return vendaRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venda não encontrada: id " + id));
    }

    public List<Venda> listarPorPeriodo(LocalDateTime inicio, LocalDateTime fim) {
        return vendaRepository.findByDataHoraBetweenOrderByDataHoraDesc(inicio, fim);
    }

    /**
     * Corrige a forma de pagamento de uma venda já registrada — cenário típico:
     * o operador de caixa selecionou a forma errada na hora da venda.
     * ADMIN pode corrigir diretamente. Qualquer outro perfil (CAIXA) só consegue
     * se informar login e senha de um usuário ADMIN ativo — a correção fica
     * "assinada" por esse administrador.
     */
    @Transactional
    public Venda editarFormaPagamento(Long id, EditarFormaPagamentoRequest request, Usuario usuarioLogado) {
        Venda venda = buscarPorId(id);

        if (usuarioLogado.getPerfil() != Perfil.ADMIN) {
            autorizarComoAdmin(request.usuarioAutorizacaoLogin(), request.senhaAutorizacao());
        }

        venda.setFormaPagamento(request.formaPagamento());
        venda.getPagamentos().clear();
        venda.getPagamentos().add(PagamentoVenda.builder()
                .venda(venda)
                .formaPagamento(request.formaPagamento())
                .valor(venda.getTotal())
                .build());
        return vendaRepository.save(venda);
    }

    /**
     * Corrige a data/hora de uma venda já registrada (ex: venda lançada com atraso
     * ou digitada no dia errado). Diferente de editarFormaPagamento, aqui não existe
     * fluxo de autorização por login/senha para outros perfis: a restrição é só
     * ADMIN, garantida pelo @PreAuthorize no controller — quem chega até aqui já
     * está autenticado como administrador.
     */
    @Transactional
    public Venda editarDataHora(Long id, EditarDataHoraRequest request) {
        Venda venda = buscarPorId(id);
        venda.setDataHora(request.dataHora());
        return vendaRepository.save(venda);
    }

    private void autorizarComoAdmin(String login, String senha) {
        if (login == null || login.isBlank() || senha == null || senha.isBlank()) {
            throw new BusinessException("Login e senha de um administrador são obrigatórios para esta edição");
        }

        Usuario admin = usuarioRepository.findByLogin(login)
                .orElseThrow(() -> new BusinessException("Autorização inválida: usuário não encontrado"));

        if (admin.getPerfil() != Perfil.ADMIN) {
            throw new BusinessException("Autorização inválida: usuário informado não é administrador");
        }
        if (!admin.isAtivo()) {
            throw new BusinessException("Autorização inválida: usuário administrador está inativo");
        }
        if (!passwordEncoder.matches(senha, admin.getSenha())) {
            throw new BusinessException("Autorização inválida: senha incorreta");
        }
    }

    @Transactional
    public void excluir(Long id) {
        Venda venda = buscarPorId(id);
        devolverEstoque(venda);
        vendaRepository.delete(venda);
    }

    @Transactional
    public void excluirTodas() {
        List<Venda> vendas = vendaRepository.findAll();
        vendas.forEach(this::devolverEstoque);
        vendaRepository.deleteAll();
    }

    private void devolverEstoque(Venda venda) {
        for (ItemVenda item : venda.getItens()) {
            Produto produto = item.getProduto();
            produto.setQuantidadeEstoque(produto.getQuantidadeEstoque() + item.getQuantidade());
            produtoRepository.save(produto);
        }
    }
}