# Concord — auditoria de UI/UX e E2E exploratório

**Data:** 15/11/2026 · **Base:** commit `0ae91d8` · **Versão do projeto:** 1.1.1  
**Ambiente efetivamente testado:** cliente web de desenvolvimento, navegador integrado Chromium no Windows, viewport observado de 1280 × 720, API local real, dois participantes sintéticos em duas abas. Nenhuma mudança no produto foi implementada nesta auditoria.

## Diagnóstico

O Concord tem uma boa base visual: tipografia consistente, paleta escura contida, entrada sem cadastro e poucas etapas para começar. A sensação de interface pouco satisfatória parece vir principalmente da **distribuição da atenção e da falta de orientação entre estados**.

A abertura promete compartilhar uma tela rapidamente. Ao entrar, o maior elemento é um avatar decorativo, enquanto compartilhar, conversar e sair ficam em uma barra pequena que desaparece. O produto oferece bastante espaço, mas usa pouco desse espaço para ajudar a pessoa a decidir o próximo passo. Há uma mistura entre uma ferramenta discreta e técnica, uma landing page de projeto open source e uma sala social com rostos em degradê. Cada linguagem pode funcionar; juntas, sem uma hierarquia clara, produzem uma experiência menos coesa.

Essa é uma interpretação de design sustentada pelas telas e comportamentos abaixo, não uma conclusão de pesquisa com usuários. Minha recomendação é preservar a identidade escura e o citrino, reorganizar a sala em torno da tela compartilhada e tornar ações e estados mais explícitos antes de investir em novos efeitos visuais.

## Cobertura e limites do E2E

Teste exploratório pela interface, com backend real, complementado por inspeção do código. Não é uma suíte automatizada de regressão nem uma certificação de acessibilidade.

| Fluxo | Resultado observado |
|---|---|
| Página inicial sem nome | Criar e entrar desabilitados; campo de nome recebe foco |
| Nome preenchido + entrar sem código | Erro visível: código deve ter entre 8 e 12 caracteres válidos |
| Criar sala | Sala criada; participante local aparece |
| Copiar convite | Feedback “Copiado”; clipboard contém o link local correto |
| Abrir convite em segunda aba | Código preenchido, contexto do convite e ação “Entrar na sala” |
| Segundo participante entrar | Presença exibida nos dois clientes |
| Enviar mensagem A → B e B → A | Mensagens recebidas e exibidas |
| Histórico para participante que chegou depois | Primeira mensagem disponível no segundo cliente |
| Responder mensagem | Referência à mensagem original aparece no outro cliente |
| Abrir/fechar chat | Painel abre e fecha; abertura foca o compositor |
| Silenciar/voltar a ouvir | Estado visual e nome acessível mudam; menu de saída abre junto |
| Compartilhar tela | Modal de configuração abre; cancelar retorna à sala |
| Sair e entrar pelo código com outro cliente presente | Histórico preservado |
| Todos saem, depois reentrada no mesmo código | Chat vazio, conforme o caráter efêmero |
| Enter no campo de nome | Não executa a ação principal |
| Preparação automática do microfone | Ficou pendente e depois exibiu aviso de timeout; entrada e chat continuaram funcionando |
| Viewport estreito | Solicitado 390 × 844, mas a ferramenta manteve 1280 × 720; não validado visualmente |

**Não validados:** envio/recepção de mídia real, som audível, captura de monitor/janela, SFU/TURN entre redes, múltiplas transmissões, recuperação de rede, renovação longa de credenciais, leitor de tela, dispositivos móveis reais e empacotamento desktop. Não foi concedido acesso a microfone nem compartilhado conteúdo pessoal. O timeout do microfone pode ser específico do navegador de automação; não o classifico como falha universal do serviço de voz.

O comando `pnpm` falhou no ambiente com “unable to open database file”. O teste usou as entradas Node já instaladas do Vite e da API. A rede isolada exigiu processos de desenvolvimento fora do sandbox. As portas finais foram 5175 e 3002, com convites locais. A primeira tentativa usou `127.0.0.1` como destino da API, incompatível com a CSP atual; a configuração foi corrigida para `localhost`, sem alterar a política. Esses problemas de preparação não são defeitos visuais do produto.

## Evidências visuais

### Entrada

![Página inicial](01-inicio.png)

A composição é limpa, mas o acesso divide atenção com marketing, download desktop e informações do projeto. A imagem foi capturada após sair de uma sala; nome e código estão preenchidos.

### Sala com dois participantes

![Sala com dois participantes](02-sala.png)

Os cartões de participantes ocupam praticamente o palco inteiro. O espaço destinado à interação está concentrado na pequena barra inferior.

### Compartilhamento

![Modal de compartilhamento](03-compartilhar.png)

A barra da sala aparece sobre o rodapé do modal. O grande espaço central é ocupado apenas por uma instrução para abrir outro seletor.

### Chat

![Chat em uso](04-chat.png)

O painel funciona, mas os controles globais estão invisíveis neste estado e há metadados com corpo muito pequeno.

### Sala sem outras pessoas

![Sala sozinho](06-sala-sozinho.png)

O avatar próprio ganha mais destaque que convidar alguém ou começar uma transmissão.

## Achados e correções propostas

**Prioridade:** P1 = corrigir primeiro, pois afeta orientação ou operação principal; P2 = próxima rodada de refinamento; P3 = polimento. “Observado” significa reproduzido na interface; “código” identifica inferência que ainda precisa de validação específica.

### 1. P1 — Controles essenciais desaparecem mesmo sem transmissão

**Evidência:** observado na sala e no chat. `App.vue:306` agenda ocultação após 3 segundos; `styles.css:233` aplica opacidade zero e desativa eventos do ponteiro, salvo hover/foco. A regra não depende de fullscreen ou conteúdo compartilhado.

**Impacto:** quem acabou de entrar perde as pistas para compartilhar, abrir chat, controlar áudio ou sair. Enquanto digita no chat, a movimentação não ocorre dentro do palco que reativa os controles. A experiência lembra um player de vídeo, embora o estado atual seja uma sala de conversa sem vídeo.

**Correção:** manter a barra visível no modo normal. Ocultar apenas controles de visualização em fullscreen, com mídia ativa; não ocultar enquanto houver menu aberto, foco de teclado ou ação pendente. No desktop, usar rótulos curtos: “Microfone”, “Ouvir”, “Compartilhar”, “Chat”, “Sair”.

**Aceite:** após 30 segundos parado na sala sem transmissão e durante composição de mensagem, as cinco ações continuam visíveis e acionáveis.

### 2. P1 — Estado inicial da sala não ensina o próximo passo

**Evidência:** observado sozinho. O estado vazio com CTA existe em `App.vue:579`, mas exige `participants.length === 0`; a própria pessoa já consta na lista após entrar.

**Impacto:** a tela parece vazia, apesar de conter um avatar grande. “Na conversa” informa presença, mas não explica que ninguém mais entrou nem destaca o convite.

**Correção:** separar “nenhuma tela compartilhada” de “nenhum participante”. Mostrar “Sua sala está pronta”, “Convide alguém ou compartilhe uma tela”, com “Copiar convite” e “Compartilhar tela”. Exibir o participante local de forma compacta.

**Aceite:** criar sala sozinho mostra os próximos passos sem depender de hover; entrada de outra pessoa atualiza o estado sem saltos desnecessários.

### 3. P1 — Barra da sala sobreposta ao modal

**Evidência:** screenshot 03. `styles.css:232` dá `z-index:20` ao dock, enquanto o backdrop do modal tem `z-index:10` em `styles.css:315`. O shell usa `inert`, que bloqueia interação, mas não corrige empilhamento visual.

**Impacto:** controles de um contexto anterior parecem fazer parte do diálogo; a interface aparenta estar quebrada e deixa dúvida sobre o que ainda pode ser usado.

**Correção:** estabelecer camadas explícitas para conteúdo, controles, popovers, backdrop e diálogo; garantir que o modal cubra integralmente o shell. Restaurar foco ao acionador ao fechar.

**Aceite:** nenhuma barra, tooltip ou toast do contexto anterior aparece acima do modal; Tab permanece no diálogo e Escape retorna ao acionador.

### 4. P1 — Participantes e telas têm o mesmo peso estrutural

**Evidência:** grandes cartões observados com uma e duas pessoas. No código, `gridLayout` em `App.vue` soma participantes, telas remotas e tela local para calcular a mesma grade. O comportamento com transmissão real não foi testado nesta rodada.

**Impacto esperado:** ao compartilhar, avatares disputam área com o conteúdo que precisa ser lido. A intenção “stage first” do guia de design não se reflete nessa modelagem.

**Correção:** separar layout de mídia de layout de presença. Sem compartilhamento: grupo compacto de pessoas e orientação central. Uma tela: tela dominante com participantes em faixa recolhível. Várias telas: grade somente de transmissões, com opção de foco. Preservar participantes e estado de áudio acessíveis fora do vídeo.

**Aceite:** com 4 participantes e uma tela, a tela recebe a maior área útil; entrar uma nova pessoa não reduz automaticamente a transmissão a um cartão equivalente ao avatar.

### 5. P2 — Configuração de áudio mistura ativar/silenciar e abrir opções

**Evidência:** clicar para silenciar a sala também abriu o menu “Fone”. `AudioMenu.vue` abre em hover, foco e clique no contêiner; o botão interno alterna o estado. Opções de participantes dependem de clique direito ou Shift+F10 no cartão.

**Impacto:** dois efeitos em uma mesma ação; controles avançados pouco descobríveis, especialmente no toque. O cartão recebe foco e anuncia opções de áudio, mas não possui um acionador visível equivalente.

**Correção:** botão principal alterna áudio; uma seta/botão adjacente abre dispositivos e volume. Participantes recebem um botão “Mais opções” com nome acessível. Enter e Espaço devem abrir o menu desse botão.

**Aceite:** silenciar não abre painel; opções podem ser alcançadas por mouse, teclado e toque sem depender de clique direito.

### 6. P2 — A preparação do microfone deixa o estado ambíguo

**Evidência:** “Preparando microfone…” permaneceu por várias interações antes do timeout. Ao mesmo tempo, o cartão dizia “Na conversa”. A causa da indisponibilidade de mídia não foi estabelecida.

**Impacto:** presença, conexão à sala e disponibilidade de voz parecem o mesmo estado. A pessoa pode pensar que já está pronta para falar ou que todo o app travou.

**Correção:** preferir ativação explícita do microfone ou uma preparação curta e opcional. Exibir “Você entrou sem microfone” / “Aguardando permissão” / “Microfone indisponível”, conforme evidência real. Dar ação persistente “Tentar novamente” e orientação específica quando a causa for conhecida.

**Aceite:** chat continua disponível; um microfone pendente não bloqueia saída; erro de áudio tem recuperação localizada e não depende apenas de toast temporário.

### 7. P2 — Legibilidade sacrificada em favor de densidade técnica

**Evidência:** nomes a 12 px, status de participante a 9 px, aviso de privacidade do chat a 10 px, ajuda do compositor a 9 px, vários rótulos em caixa alta e fonte monoespaçada. Confirmado em `styles.css` e nas telas.

**Impacto:** metadados úteis se tornam difíceis de ler, enquanto há muito espaço vazio no palco. O aspecto “técnico” passa a competir com conforto.

**Correção:** textos de interface em torno de 14 px; ajuda e metadados normalmente em 12–13 px; reservar mono para código da sala e dados técnicos opcionais. Ajustar hierarquia usando peso e espaçamento. Medir os pares reais de contraste, inclusive estados de erro, foco e desabilitado.

**Aceite:** revisão a 100% e 200% de zoom, sem cortes nem perda de ações; texto comum atende 4,5:1 quando aplicável. Tamanho pequeno, sozinho, não prova violação de contraste. Não foi realizada medição completa WCAG nesta auditoria.

### 8. P2 — Modal web grande para uma etapa intermediária

**Evidência:** screenshot 03: título pergunta qual fonte mostrar, mas a escolha real só ocorrerá no seletor nativo seguinte. Há um seletor desabilitado para uma única taxa fixa de 30 FPS.

**Impacto:** a ação simples parece exigir configuração técnica; o diálogo usa área de um seletor com miniaturas sem ter miniaturas na web.

**Correção:** variante web compacta. Ação principal “Escolher tela ou janela”; resolução sob “Qualidade” opcional, 720p como padrão. Apresentar “30 FPS” como informação estática ou omitir do fluxo básico. Manter explicação de áudio próxima da opção. A variante desktop pode continuar espaçosa por conter fontes visuais.

**Aceite:** configuração padrão alcança o seletor do navegador com uma decisão clara; cancelar qualquer etapa mantém a sala utilizável.

### 9. P2 — Teclado e validação do acesso pouco previsíveis

**Evidência:** Enter no nome não faz nada; entrar com código vazio dispara erro. O erro informa comprimento e “caracteres válidos” sem esclarecer o formato em linguagem concreta.

**Correção:** usar formulário com submit explícito para a ação principal do contexto; distinguir criar de entrar; erro junto ao campo, associado por `aria-describedby`, com `aria-invalid` quando pertinente. Exemplo de código e orientação anterior ao erro. Não deslocar foco arbitrariamente ao digitar.

**Aceite:** preencher nome e pressionar Enter executa a ação principal claramente indicada; erro de código mantém o nome, destaca o campo e é anunciado.

### 10. P2 — Identidade visual transmite três personalidades

**Evidência:** paleta carvão/citrino e tipografia técnica; avatares grandes e expressivos em degradê; rodapé com coração e lista de tecnologias. O guia declara “no mascot” e uma sala discreta, mas o rosto decorativo domina a experiência atual.

**Interpretação:** os avatares não são intrinsecamente ruins. O problema é a escala e a relação com a proposta do produto.

**Correção:** manter Geist, carvão e citrino. Reduzir avatar para presença, sem torná-lo peça central; definir uma linguagem de avatar coerente. Mover stack e crédito detalhado para “Sobre”. Substituir a duplicação “Sala ao vivo / Palco da sala” por informação útil: participantes, conteúdo ativo ou estado de conexão.

**Aceite:** em teste de cinco segundos, a pessoa identifica a ação principal antes do elemento decorativo; textos de projeto não competem com entrar/convidar.

### 11. P2 — Linguagem de implementação no chat e status pouco específico

**Evidência:** “Até 500 mensagens na memória do servidor. Quando a última conexão cai, o histórico é apagado.” Código da sala, “Sala privada”, “Sala ao vivo” e “Palco da sala” repetem contexto, mas o cabeçalho não apresenta um estado de conexão explícito. O CSS ainda contém `.connection-state`, ausente do cabeçalho atual.

**Correção:** no chat, “As mensagens desaparecem quando todos saem”; detalhes exatos de retenção em ajuda acessível. Na sala, separar “Conectado à sala” de “Microfone silenciado”. Em reconexão, manter aviso persistente próximo dos controles e indicar o que continua utilizável. A recuperação de rede precisa de teste próprio antes de aprovar esse estado.

**Aceite:** participantes entendem a duração do histórico sem conhecer servidor/WebSocket; presença e voz não são confundidas.

## Referências de mercado e princípios

Consulta documental em 15/11/2026. Não executei testes comparativos ao vivo nos concorrentes. As recomendações abaixo são adaptações ao objetivo do Concord, não uma proposta de reproduzir a aparência de outro serviço.

| Referência | Padrão documentado | Aplicação no Concord |
|---|---|---|
| [Discord — Go Live e Screen Share](https://support.discord.com/hc/en-us/articles/360040816151-Go-Live-and-Screen-Share) | Compartilhar a partir do contexto de voz e ajustar qualidade da transmissão | Manter compartilhar e estado da transmissão descobríveis; separar participantes de conteúdo |
| [Google Meet — verificar áudio e vídeo](https://support.google.com/meet/answer/10409699?co=GENIE.Platform%3DDesktop) | Verificação e escolha de dispositivos antes de entrar | Oferecer preparação opcional e clara de áudio, mantendo entrada rápida sem microfone |
| [Slack — Huddles](https://slack.com/help/articles/4402059015315-Use-huddles-in-Slack) | Conversa em tempo real com compartilhamento e espaço de texto relacionado | Dar continuidade entre voz, conteúdo e chat; preservar o diferencial efêmero do Concord |
| [Nielsen Norman Group — heurísticas](https://www.nngroup.com/articles/ten-usability-heuristics/) | Estado visível, consistência, reconhecimento e recuperação | Barra persistente, nomenclatura clara e erros com próximo passo |
| [W3C — contraste](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum) | Contraste mínimo depende do tipo de texto | Medir cores e estados reais; não presumir acessibilidade pelo tema escuro |
| [W3C — tamanho de alvo](https://www.w3.org/WAI/WCAG22/Understanding/target-size-minimum) | AA: 24 × 24 CSS px ou exceções; critério aprimorado: 44 × 44 | Preferir 44 px para ações frequentes de toque; os controles atuais de 40/44 px não são automaticamente uma falha AA |

## Direção proposta para a interface

### Entrada

Manter uma promessa curta e o formulário como principal região de ação. Nome, botão “Criar sala” e alternativa “Entrar com código”. Quando houver convite, destacar somente “Entrar na sala” como principal. Reduzir o anúncio de download a um link secundário. Mensagem de áudio: “Você entra com o microfone desligado”.

### Sala sem transmissão

Cabeçalho compacto: marca, identificação da sala, estado de conexão e “Convidar”. Participantes em faixa compacta. Centro com “Pronto para compartilhar?” e CTA. Barra inferior persistente com rótulos. Chat opcional à direita.

### Sala com transmissão

Tela compartilhada domina o centro; identidade do apresentador e estado de áudio próximos do conteúdo. Pessoas em faixa recolhível. Controles de chamada permanecem estáveis. Fullscreen prioriza conteúdo e permite ocultar apenas controles apropriados. Duas ou mais transmissões usam grade específica de mídia e foco explícito.

### Escala visual sugerida

Corpo 14–16 px, metadados 12–13 px, títulos de painel 18–22 px. Manter espaçamentos de 8/16/24 px e reduzir bordas redundantes. Usar citrino para ação principal/seleção, verde para conexão saudável e vermelho para erro/saída; acompanhar cor com texto ou ícone inequívoco. Reavaliar amarelo em “silenciar áudio”: hoje `.active` significa coisas diferentes conforme o botão.

## Ordem de implementação e validação

| Etapa | Entrega | Validação necessária |
|---|---|---|
| 1 — Operação clara | Barra persistente, modal acima do shell, estado inicial útil | Criar sala, aguardar, abrir chat e modal; navegação só com teclado |
| 2 — Conteúdo dominante | Separar grade de telas e presença; convite mais visível | 1/4/8 pessoas, 0/1/2 telas, chat aberto e fechado |
| 3 — Áudio e entrada | Acionadores separados de áudio, preparação clara, submit do formulário | Permissão concedida/negada/pendente, sem dispositivo, Enter/Escape/Tab |
| 4 — Refinamento | Tipografia, microcopy, avatar e redução de chrome | Zoom 200%, contraste medido, largura 320/390/768/1280, teclado virtual |
| 5 — Coerência mantida | Atualizar `design.md` e referências visuais para o resultado aprovado | Guia e componentes descrevem a mesma interface |

**Teste de usabilidade recomendado:** cinco pessoas que não conhecem o projeto executam criar sala, convidar, entrar, compartilhar, alternar áudio, mandar mensagem e sair. Medir tempo para primeira ação, erros de mute e pedidos de ajuda. Metas propostas, ainda não medidas: localizar compartilhar em até cinco segundos; entender o estado do microfone sem hover; completar convite sem instrução externa. Uma amostra pequena ajuda a encontrar fricções, mas não produz estimativas estatísticas de conversão.

## O que preservar

- Entrada sem conta e nome simples.
- Convite com contexto e código preenchido.
- Feedback de cópia confirmado no clipboard.
- Chat com resposta contextual e histórico efêmero funcionando entre clientes.
- Foco automático no compositor ao abrir o chat.
- Tokens de cor, fonte local e suporte declarado a movimento reduzido.
- Ações frequentes com alvos razoáveis de 44 px no desktop.

## Rastreabilidade e pendências

Arquivos centrais: `apps/client/src/renderer/App.vue`, `styles.css`, `components/CallControls.vue`, `components/AudioMenu.vue`, `components/SourcePicker.vue` e `design.md`. As referências de linha correspondem ao commit auditado.

Além do E2E de mídia e mobile pendente, revisar: comportamento do chat sobreposto com teclado virtual; topo fixo de 96 px em telas pequenas; foco em menus; estados com nomes longos; estados de reconexão; contraste de cada combinação real. São itens a investigar, não falhas reproduzidas nesta execução.

**Decisão sugerida:** começar pela barra, estado inicial e empilhamento do modal. Depois separar presença de compartilhamento. Essas mudanças atacam diretamente a sensação de vazio, pouca orientação e acabamento inconsistente observada no teste.
