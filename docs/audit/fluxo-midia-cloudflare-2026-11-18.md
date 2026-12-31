# Concord | Revisão do fluxo de mídia Cloudflare

18 de novembro de 2026 · Branch `codex/livekit-cloud` · Base da revisão `f3da123`, com a correção local de republicação já presente.

**No ensaio de gameplay, a imagem já saía reduzida do emissor.** As pausas têm evidência diferente. O Chromium contou congelamentos durante a reprodução, inclusive em uma sessão que passou mais de 12 minutos sem nova negociação registrada. A revisão encontrou duas falhas de recuperação que podem deixar uma tela sem mídia após uma mudança de sessão. Os arquivos da partida não mostram que essas falhas ocorreram durante as travadas relatadas.

## Onde a resolução diminuiu

Comparei os campos `frameWidth` e `frameHeight` do RTP de saída e de entrada nas duas pontas das seis rodadas de gameplay. As dimensões coincidiram nas 12 comparações. Nas duas rodadas com o codec padrão, o emissor já transmitia 320×180 no início e no fim da medição. Em uma rodada de H.265, ambas as pontas passaram de 640×360 a 1280×720. Em 11 das 12 amostras, o emissor informou `qualityLimitationReason=bandwidth`.

O Concord solicita até 1280×720 e 30 FPS na captura de 720p. Ao publicar, configura uma codificação por tela, com teto de 2 Mb/s, `contentHint=motion` e preferência por manter a cadência. Essa política permite ao Chromium reduzir a resolução. O motivo `bandwidth` descreve a limitação percebida pelo navegador. Estas coletas não distinguem o peso do teto configurado, da estimativa de banda e das condições do caminho até o SFU. Nos arquivos dos participantes, envio a 720p e recepção a 360p foram medidos em horários diferentes. [Medições das partidas e do replay](./gameplay-diagnosticos-2026-11-17.md) · [Preferência de degradação do WebRTC](https://www.w3.org/TR/mst-content-hint/#rtcdegradationpreference)

## O que aconteceu durante as pausas

No arquivo `(4).json`, os 14 eventos locais de mídia concentram-se nos primeiros 3,154 s do histórico. Cerca de 12 min 35 s depois, o mesmo relatório mostrava 22 congelamentos, somando 20,916 s. Nesse histórico há uma preparação do transporte e uma assinatura remota. Nenhuma recuperação nem descarte da conexão foi registrado. Isso enfraquece a hipótese de que cada pausa tenha sido causada por renegociação da sala. O contador de congelamentos mede intervalos entre quadros apresentados e não identifica sozinho em que etapa os quadros atrasaram.

Nas janelas de dois segundos de `(4)` e `(5)`, ambos os receptores decodificaram 59 quadros. O tempo médio de decodificação foi de 1,20 ms e 1,10 ms por quadro, respectivamente. Nenhum novo congelamento ocorreu nessas janelas. A origem da pausa simultânea da imagem e do som do jogo permanece em aberto. [Definição de congelamento no WebRTC](https://www.w3.org/TR/webrtc-stats/#dom-rtcinboundrtpstreamstats-freezecount)

## Publicação, negociação e reprodução

| Etapa | Comportamento verificado |
| --- | --- |
| Transporte e publicação | O cliente prepara um `RTCPeerConnection` por sessão. A fila serializa alterações de SDP. Uma oferta publica o vídeo e, quando presente, o áudio da tela em transceivers separados. O backend anuncia as publicações aceitas. |
| Assinatura pelo espectador | O cliente pede as trilhas por sessão e nome. Quando o SFU envia uma oferta, o cliente a aplica, gera a resposta e a devolve ao SFU. Os MIDs da operação identificam os receptores negociados. |
| Perda temporária | Uma desconexão ICE transitória tem tolerância de oito segundos antes de a sincronização solicitar reconstrução. Uma conexão que chega a `failed` entra na recuperação. Uma trilha temporariamente muda pode voltar a receber no mesmo transceiver. |
| Reprodução | O componente mantém elementos separados para vídeo e áudio do jogo. Cada elemento recebe um `MediaStream` com a respectiva trilha. A identidade da tela depende do participante e da sessão. O foco e o tamanho da grade alteram a apresentação local. |

## Falhas reproduzidas e corrigidas

1. **A interface podia receber trilhas antes da confirmação do SFU.** O evento `ontrack` pode ocorrer ao aplicar a oferta. O cliente já tinha cadastrado os MIDs e expunha as trilhas nesse instante. Se o envio da resposta a `/renegotiate` recebesse HTTP 409 ou 429, a recuperação podia considerar a assinatura pronta. Agora o cliente aguarda a conclusão da negociação, associa o MID ao transceiver e só então entrega as trilhas à interface. Se a troca fica incompleta, substitui a conexão e restaura as assinaturas. Uma recusa inicial ao pedido de trilhas continua permitindo nova tentativa na mesma conexão. [Ciclo de negociação do Cloudflare](https://developers.cloudflare.com/realtime/sfu/concepts/negotiation/)
2. **Uma trilha viva podia permanecer ligada a um transceiver inativo.** Uma negociação posterior pode retirar a direção de recepção sem disparar `ended`. Agora o cliente confere a direção negociada e volta a assinar a trilha afetada se ela continua anunciada. O teste verifica que o áudio da mesma tela conserva o objeto original quando apenas o receptor de vídeo precisa de recuperação. Tentativas sucessivas com direção inativa respeitam o intervalo crescente de recuperação.

## Validação

Quatro casos de regressão falharam no código anterior. O cliente final passou em 133 testes, incluindo a verificação adicional de retentativas com intervalo crescente. O servidor passou em seus 57 testes de fonte. Typecheck, lint do cliente e build do renderer também passaram.

Em uma sala efêmera do Cloudflare, usei o Chromium e a interface real do espectador com uma fonte de vídeo e um tom gerados localmente. Simulei uma recusa HTTP 409 na resposta à oferta de assinatura. A interface aguardou a confirmação, o cliente abriu uma segunda sessão e a reprodução retomou com quadros avançando e sinal de áudio no receptor. Foco, redimensionamento e entrada e saída de um terceiro participante preservaram os mesmos elementos e os mesmos `srcObject`. Esse ensaio valida a recuperação e o encaminhamento na interface. A experiência durante uma partida entre os dois PCs continua sem validação com esta correção.

Houve três execuções desse ensaio. A primeira e a última concluíram a recuperação. Na última, o vídeo avançou 43 quadros durante a verificação da interface e o sinal de áudio apresentou amplitude RMS de 0,085. Na execução intermediária, a publicação inicial falhou antes da recusa simulada, por motivo indeterminado.

As alterações estão no checkout local. A revisão usou os contadores existentes e manteve os perfis de captura e a política de codificação da release. [Serviço de mídia](../../apps/client/src/renderer/services/cloudflare/room.ts) · [Testes de recuperação](../../apps/client/src/renderer/services/cloudflare/room.test.ts) · [Componente de reprodução](../../apps/client/src/renderer/components/MediaTile.vue)
