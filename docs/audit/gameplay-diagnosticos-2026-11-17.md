# Concord | Pausas no compartilhamento de gameplay

**17 de novembro de 2026 · Horários de Brasília · Provedor indicado nos arquivos: Cloudflare SFU**

O jogo seguia fluido para quem compartilhava. Mais de um espectador relatou que imagem e áudio do jogo paravam juntos e voltavam sozinhos, inclusive durante ataques comuns. O grupo não usava microfone na conversa.

**Os relatórios confirmam congelamentos de vídeo em dois PCs espectadores do mesmo emissor.** Em um deles, 22 pausas somaram 20,9 segundos de imagem congelada. No outro, 41 pausas somaram 48,7 segundos. A causa da pausa conjunta de áudio e vídeo continua indeterminada.

## Medições durante o compartilhamento

Cada exportação contém duas amostras separadas por cerca de dois segundos. Os FPS e o bitrate abaixo são médias calculadas pela diferença dos contadores nessa janela. A última coluna mostra o histórico acumulado da trilha até a coleta. Os totais de arquivos diferentes não devem ser somados.

| Arquivo | Janela | Vídeo observado | FPS | Bitrate de vídeo | RTT até o SFU | Congelamentos acumulados |
| --- | --- | --- | ---: | ---: | ---: | --- |
| `(3).json` | 21:51:29–21:51:31 | Recebido a 640×360 | 30,0 decodificados | 1,98 Mb/s | 22 ms | 4 · 3,887 s |
| `(4).json` | 22:10:29–22:10:31 | Recebido a 640×360 | 29,5 decodificados | 2,01 Mb/s | 19 ms | 22 · 20,916 s |
| `sender.json` | 22:20:35–22:20:37 | Capturado e codificado a 1280×720 | 29,8 codificados | 1,34 Mb/s | 4 ms | Medição no emissor |
| `(5).json` | 22:23:27–22:23:29 | Recebido a 640×360 em outro PC | 29,5 decodificados | 2,08 Mb/s | 17 ms | 41 · 48,690 s |

Os nomes na tabela abreviam os arquivos `concord-media-diagnostics`. Nas três janelas de recepção, o contador de congelamentos ficou estável. As travadas registradas já tinham ocorrido.

## O que os dados permitem concluir

- **Emissor.** A fonte produziu 60 quadros e o encoder codificou os 60 durante a janela. O navegador informou `qualityLimitationReason=none`. Os totais eram 86.042 quadros na fonte e 85.981 codificados. Esses números enfraquecem a hipótese de sobrecarga contínua do encoder. Uma interrupção breve fora da janela permanece possível.
- **Resolução.** O mesmo emissor apareceu a 720p entre duas coletas de espectadores a 360p. A coleta mais próxima ocorreu 2 min 52 s depois da amostra do emissor. A versão 1.2.0 configura uma única codificação por tela, e o relatório do emissor mostra uma trilha de vídeo de saída sem RID reportado. Os arquivos não localizam o momento da mudança de resolução nem sustentam atribuí-la ao simulcast ou ao SFU.
- **Perda de pacotes.** No arquivo `(4)`, o receptor acumulou 5 pacotes de vídeo perdidos e 464 quadros descartados. No `(5)`, foram 1.529 pacotes perdidos e 234 quadros descartados. Nenhum dos dois registrou nova perda de vídeo nos dois segundos medidos. Os totais, com tempos de observação distintos, não identificam a causa de cada travada.
- **Áudio do jogo.** Em `(4)` e `(5)`, uma trilha de áudio recebida registrou uma perda adicional enquanto o vídeo seguia fluido. Em `sender.json`, as três trilhas de áudio reportadas eram de entrada. Nenhuma coleta associou uma interrupção do áudio enviado ao instante de um congelamento de vídeo. A pausa conjunta e a retomada espontânea são observações dos participantes.

As coletas anteriores acrescentam contexto. Às 18:44:56, `(1).json` mostrou envio a 720p e 29,5 FPS. Os arquivos `desktop.json` e `(2).json`, coletados às 18:56:30 e 18:58:42, continham apenas estatísticas de áudio nessas janelas.

## Investigação e estado do código

Em ensaio já realizado pelo SFU Cloudflare real, dois receptores na mesma máquina acumularam 0,19 s e 6,18 s de congelamento de vídeo em 90 s. Em outra rodada, um receptor passou cerca de 2 s sem avançar a decodificação e o tom de áudio continuou detectável. O ensaio reproduziu a pausa de vídeo. A pausa simultânea relatada no jogo segue sem reprodução confirmada.

A release pública é a **v1.2.0**, no commit `f3da123`. Existe uma correção posterior apenas no checkout local: se uma tentativa de reconexão falhar ao restaurar a sessão ou as publicações, o cliente volta a tentar publicar as trilhas de tela. A correção passou por 186 testes, typecheck, lint do cliente e build. Ela cobre uma falha de reconexão distinta das pausas que já se recuperam sozinhas.

## Comparação de encoders durante gameplay, 23h39–23h46

Neste PC, o padrão de vídeo do Concord negociou **VP8 com libvpx em software**. Ao oferecer H.265 para a tela, o Chromium usou **MediaFoundationVideoEncodeAccelerator (AMDh265Encoder)** e informou `powerEfficientEncoder=true`. Com H.264, informou **OpenH264** e `false`. Em todas as rodadas, o codec recebido pelo espectador coincidiu com o do emissor. Os JSONs das partidas anteriores não registram a implementação do encoder.

O teste passou pelo SFU Cloudflare de produção em salas de teste. Emissor e espectador usaram o Electron 44.0.0 e o Chromium 152.0.7977.54 na mesma máquina Windows, com AMD Radeon Graphics. A captura ficou restrita à aba do jogo. Cada rodada repetiu o trecho entre os segundos 4 e 50 do replay Cityscape do HexGL, com cerca de 45 s de medição. A publicação solicitou 720p, até 30 FPS e até 2 Mb/s, em uma camada. A ordem foi VP8, H.265, H.264, H.264, H.265 e VP8. [Jogo e replay usados](https://github.com/BKcore/HexGL/tree/master/replays/cityscape-casual) · [Codecs aceitos pelo SFU](https://developers.cloudflare.com/realtime/sfu/platform/limits/#supported-codecs)

| Codec e encoder | FPS decodificados por rodada | Resolução recebida ao fim de cada rodada | Congelamentos em 90 s | Tempo congelado |
| --- | --- | --- | ---: | ---: |
| VP8 · libvpx | 20,0 / 20,7 | 320×180 / 320×180 | 29 | 11,65 s |
| H.265 · GPU AMD | 22,5 / 19,6 | 1280×720 / 960×540 | 47 | 14,93 s |
| H.264 · OpenH264 | 19,8 / 20,4 | 320×180 / 480×270 | 17 | 5,65 s |

H.265 entregou mais resolução ao fim das duas rodadas e acumulou mais tempo de imagem congelada. Na segunda, a média de codificação foi de 51 ms por quadro. O Chromium indicou limitação por banda nas duas extremidades da janela dessa rodada e nas duas rodadas de VP8. A perda de pacotes de vídeo no receptor teve variação zero nas seis janelas. Como a resolução efetiva e as condições de cada conexão variaram, os dados não isolam o custo do encoder como causa das pausas. A compilação das cópias de teste coincidiu com os segundos finais da segunda rodada de H.264.

Os resultados de vídeo usam as diferenças de `framesDecoded`, `freezeCount` e `totalFreezesDuration` do Chromium. A trilha de áudio recebeu amostras Opus, mas `totalAudioEnergy` no receptor ficou em zero. A continuidade audível do som do jogo e a experiência do colega em outro PC permanecem sem validação neste ensaio. [Definições dos contadores WebRTC](https://www.w3.org/TR/webrtc-stats/)

### Comparação na partida de vocês

Há duas cópias locais no diretório `apps/client/out/comparacao-gameplay-2026-11-17`. No PC de quem compartilha, abra `Padrao.cmd` para a primeira partida e, depois de fechar essa cópia, `H265.cmd` para a segunda. Use o mesmo jogo, espectador e perfil de 720p com áudio do jogo. O colega pode usar o Concord habitual se o dispositivo dele decodificar H.265. Basta comparar a frequência das pausas e se o áudio acompanha a imagem. As duas cópias foram verificadas até a entrada na sala com o controle de compartilhamento disponível.
