package com.pdvgenerico.service;

import com.pdvgenerico.dto.PushSubscriptionRequest;
import com.pdvgenerico.model.Perfil;
import com.pdvgenerico.model.PushSubscription;
import com.pdvgenerico.model.Usuario;
import com.pdvgenerico.repository.PushSubscriptionRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushService;
import nl.martijndwars.webpush.Subscription;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.Security;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Envia notificações push (Web Push / VAPID) para o navegador/celular dos
 * usuários ADMIN sempre que uma venda é registrada ou o caixa é
 * aberto/fechado. Não lança exceção se o envio falhar — notificação é um
 * "extra", nunca deve derrubar a operação principal (a venda já foi salva
 * de qualquer forma).
 */
@Service
public class NotificacaoService {

    private static final Logger log = LoggerFactory.getLogger(NotificacaoService.class);

    private final PushSubscriptionRepository pushSubscriptionRepository;
    private final PushService pushService;
    private final boolean configurado;
    private final TransactionTemplate transacao;

    // Os envios rodam FORA da transação da venda/caixa e em no máximo 2 threads: a venda não espera
    // o serviço de push do navegador e as notificações usam no máximo 2 das conexões do banco.
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(200), runnable -> {
                Thread thread = new Thread(runnable, "push-notificacoes");
                thread.setDaemon(true);
                return thread;
            });

    public NotificacaoService(
            PushSubscriptionRepository pushSubscriptionRepository,
            PlatformTransactionManager transactionManager,
            @Value("${app.vapid.public-key:}") String vapidPublicKey,
            @Value("${app.vapid.private-key:}") String vapidPrivateKey,
            @Value("${app.vapid.subject:mailto:contato@lojapresentededeus.com.br}") String vapidSubject
    ) throws GeneralSecurityException {
        this.pushSubscriptionRepository = pushSubscriptionRepository;
        this.transacao = new TransactionTemplate(transactionManager);
        this.configurado = !vapidPublicKey.isBlank() && !vapidPrivateKey.isBlank();

        Security.addProvider(new BouncyCastleProvider());

        if (configurado) {
            PushService service = new PushService();
            service.setPublicKey(vapidPublicKey);
            service.setPrivateKey(vapidPrivateKey);
            service.setSubject(vapidSubject);
            this.pushService = service;
        } else {
            this.pushService = null;
        }
    }

    @PreDestroy
    void encerrarEnvios() {
        executor.shutdown();
    }

    @PostConstruct
    void avisarSeNaoConfigurado() {
        if (!configurado) {
            log.warn("Notificações push desativadas: defina VAPID_PUBLIC_KEY e VAPID_PRIVATE_KEY " +
                    "nas variáveis de ambiente para habilitar (veja instruções no README).");
        }
    }

    @Transactional
    public void inscrever(PushSubscriptionRequest request, Usuario usuarioLogado) {
        String dispositivo = limparDispositivo(request.dispositivo());
        pushSubscriptionRepository.findByEndpoint(request.endpoint()).ifPresentOrElse(
                existente -> {
                    // mesmo endpoint podendo re-inscrever (ex: trocou de usuário no mesmo
                    // navegador) — atualiza o dono em vez de duplicar
                    existente.setUsuario(usuarioLogado);
                    existente.setP256dh(request.keys().p256dh());
                    existente.setAuth(request.keys().auth());
                    // inscrição criada pelo service worker (renovação em segundo plano) não traz o
                    // aparelho — nesse caso mantém o que já estava gravado
                    if (dispositivo != null) {
                        existente.setDispositivo(dispositivo);
                    }
                    pushSubscriptionRepository.save(existente);
                },
                () -> pushSubscriptionRepository.save(PushSubscription.builder()
                        .usuario(usuarioLogado)
                        .endpoint(request.endpoint())
                        .p256dh(request.keys().p256dh())
                        .auth(request.keys().auth())
                        .dispositivo(dispositivo)
                        .criadoEm(LocalDateTime.now())
                        .build())
        );
    }

    @Transactional
    public void desinscrever(String endpoint) {
        pushSubscriptionRepository.findByEndpoint(endpoint).ifPresent(pushSubscriptionRepository::delete);
    }

    /**
     * Resultado de uma rodada de envios (usado nos logs e no botão de teste).
     * Cada item de "detalhes" descreve uma inscrição: de quem é, qual serviço
     * de push do navegador a atende (ex.: web.push.apple.com) e o resultado.
     */
    public record ResultadoEnvio(boolean configurado, int totalInscricoes, int enviadas, int removidas, int falhas, List<String> detalhes) {}

    /**
     * Envia uma notificação para todos os ADMINs ativos, em todos os
     * dispositivos que cada um tiver inscrito. Se usuarioIgnorarId for
     * informado, as inscrições desse usuário ficam de fora (hoje as chamadas
     * passam null: todo ADMIN recebe, inclusive quem fez a ação).
     */
    public void notificarAdmins(String titulo, String corpo, String url, Long usuarioIgnorarId) {
        if (!configurado) {
            return;
        }
        // Dentro de uma venda/abertura de caixa: só envia DEPOIS que a transação for confirmada
        // (se der erro e desfizer, ninguém é avisado de algo que não aconteceu).
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    agendarEnvio(titulo, corpo, url, usuarioIgnorarId);
                }
            });
        } else {
            agendarEnvio(titulo, corpo, url, usuarioIgnorarId);
        }
    }

    private void agendarEnvio(String titulo, String corpo, String url, Long usuarioIgnorarId) {
        try {
            executor.execute(() -> {
                try {
                    transacao.executeWithoutResult(status -> dispararParaAdmins(titulo, corpo, url, usuarioIgnorarId));
                } catch (Exception e) {
                    log.warn("Push '{}': falha ao enviar em segundo plano: {}", titulo, e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("Push '{}': fila de envios cheia, notificação descartada.", titulo);
        }
    }

    /** Dispara uma notificação de teste para todos os ADMINs e devolve o que aconteceu com cada inscrição. */
    @Transactional
    public ResultadoEnvio enviarTeste() {
        return dispararParaAdmins("Teste de notificação", "Se você está vendo isto, as notificações estão funcionando.", "/inicio", null);
    }

    private ResultadoEnvio dispararParaAdmins(String titulo, String corpo, String url, Long usuarioIgnorarId) {
        if (!configurado) {
            return new ResultadoEnvio(false, 0, 0, 0, 0,
                    List.of("Chaves VAPID não configuradas no servidor (VAPID_PUBLIC_KEY / VAPID_PRIVATE_KEY)."));
        }

        List<PushSubscription> inscricoes = pushSubscriptionRepository
                .findByUsuario_PerfilAndUsuario_AtivoTrue(Perfil.ADMIN);

        List<PushSubscription> destinatarios = new ArrayList<>();
        for (PushSubscription inscricao : inscricoes) {
            if (usuarioIgnorarId != null && inscricao.getUsuario().getId().equals(usuarioIgnorarId)) {
                continue;
            }
            destinatarios.add(inscricao);
        }

        List<String> detalhes = new ArrayList<>();
        if (destinatarios.isEmpty()) {
            // é este o aviso que explica "parei de receber": nenhum aparelho de ADMIN inscrito
            log.warn("Push '{}': nenhuma inscrição de ADMIN para notificar (inscrições de admin no banco: {}).",
                    titulo, inscricoes.size());
            detalhes.add("Nenhum ADMIN tem aparelho inscrito. Abra o app como ADMIN e toque em \"Ativar notificações\".");
            return new ResultadoEnvio(true, 0, 0, 0, 0, detalhes);
        }

        String payload = montarPayloadJson(titulo, corpo, url);
        int enviadas = 0;
        int removidas = 0;
        int falhas = 0;

        for (PushSubscription inscricao : destinatarios) {
            String quem = descreverDestino(inscricao);
            int status = enviar(inscricao, payload);

            if (status >= 200 && status < 300) {
                enviadas++;
                detalhes.add(quem + ": enviada");
            } else if (status == 404 || status == 410) {
                removidas++;
                detalhes.add(quem + ": inscrição expirada e removida (ative as notificações de novo nesse aparelho)");
                log.warn("Push '{}': inscrição de {} expirou (HTTP {}) e foi removida.", titulo, quem, status);
            } else {
                falhas++;
                String motivo = status < 0 ? "erro de conexão/envio" : "HTTP " + status;
                detalhes.add(quem + ": falhou (" + motivo + ")");
                log.warn("Push '{}': falha ao enviar para {} ({}).", titulo, quem, motivo);
            }
        }

        log.info("Push '{}': {} enviada(s), {} removida(s), {} falha(s) de {} inscrição(ões).",
                titulo, enviadas, removidas, falhas, destinatarios.size());
        return new ResultadoEnvio(true, destinatarios.size(), enviadas, removidas, falhas, detalhes);
    }

    /** Devolve o status HTTP do serviço de push, ou -1 se nem chegou a obter resposta. */
    private int enviar(PushSubscription inscricao, String payload) {
        try {
            Subscription subscription = new Subscription(
                    inscricao.getEndpoint(),
                    new Subscription.Keys(inscricao.getP256dh(), inscricao.getAuth())
            );
            Notification notification = new Notification(subscription, payload);
            var resposta = pushService.send(notification);

            int status = resposta.getStatusLine().getStatusCode();
            // 404/410: o navegador cancelou essa inscrição (app desinstalado, permissão
            // revogada etc.) — não faz sentido continuar tentando enviar pra ela
            if (status == 404 || status == 410) {
                pushSubscriptionRepository.delete(inscricao);
            }
            return status;
        } catch (Exception e) {
            // notificação é um "extra" — uma falha de envio (rede, provedor fora do ar
            // etc.) nunca deve derrubar a venda/fechamento de caixa que já foi salvo
            log.warn("Falha ao enviar notificação push (endpoint {}): {}", inscricao.getEndpoint(), e.getMessage());
            return -1;
        }
    }

    /** Ex.: "emerson — Celular Android (Chrome)" — quem recebe e em qual aparelho. */
    private String descreverDestino(PushSubscription inscricao) {
        String aparelho = inscricao.getDispositivo() != null && !inscricao.getDispositivo().isBlank()
                ? inscricao.getDispositivo()
                : palpiteDoAparelho(inscricao.getEndpoint());
        return inscricao.getUsuario().getLogin() + " — " + aparelho;
    }

    // Inscrições antigas ainda não têm o aparelho gravado: pelo menos o serviço de push
    // que as atende já diz se é Apple, Android/Chrome ou Firefox.
    private String palpiteDoAparelho(String endpoint) {
        String host = hostDe(endpoint);
        if (host.contains("apple")) return "aparelho Apple (iPhone, iPad ou Mac)";
        if (host.contains("googleapis")) return "aparelho Android ou Chrome";
        if (host.contains("mozilla")) return "aparelho com Firefox";
        return "aparelho (" + host + ")";
    }

    private String limparDispositivo(String dispositivo) {
        if (dispositivo == null) return null;
        String limpo = dispositivo.replaceAll("\\p{Cntrl}", " ").trim();
        if (limpo.isEmpty()) return null;
        return limpo.length() > 120 ? limpo.substring(0, 120) : limpo;
    }

    private String hostDe(String endpoint) {
        try {
            String host = URI.create(endpoint).getHost();
            return host != null ? host : "desconhecido";
        } catch (Exception e) {
            return "desconhecido";
        }
    }

    private String montarPayloadJson(String titulo, String corpo, String url) {
        // JSON simples montado na mão pra não puxar mais uma dependência só pra isso;
        // os três campos são texto controlado pelo próprio backend (não vem do usuário
        // final), mas escapamos aspas/quebras de linha por segurança mesmo assim.
        return "{\"titulo\":\"" + escapar(titulo) + "\",\"corpo\":\"" + escapar(corpo) + "\",\"url\":\"" + escapar(url) + "\"}";
    }

    private String escapar(String texto) {
        return texto == null ? "" : texto
                .replaceAll("[\\p{Cntrl}&&[^\\n]]", " ") // tab etc. quebrariam o JSON; \n é mantido (vira linha nova)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n");
    }
}
