# Concord para Android

Cliente nativo em Kotlin e Jetpack Compose para Android 8.0 (API 26) ou superior.
Usa o protocolo 5 de [packages/protocol](../../packages/protocol), a API do Concord e
Socket.IO por WebSocket em `/v2/realtime`. A instalação escolhe LiveKit ou Cloudflare
SFU via `GET /v1/media/config`. As credenciais dos provedores ficam no servidor.

## Instalar e entrar

1. Instale o APK de debug com `adb install -r app/build/outputs/apk/debug/app-debug.apk`
   a partir de `apps/android`, ou abra o arquivo no celular.
2. O último nome usado fica salvo no aparelho e pode ser alterado. Informe o nome e cole o link completo de convite ou digite o código de 8 a 12
   caracteres. Um convite como `https://servidor/ABCD2345` seleciona a origem do link.
   Confira o endereço mostrado antes de entrar. Com código, toque no endereço para
   trocar o servidor padrão `https://concord.opeixoto.com`.
3. A sala abre com o microfone desligado. Toque em **Ativar microfone** para conceder
   a permissão de áudio e falar. **Silenciar microfone** mantém a recepção de áudio.
   Deslize a lista de participantes para ver os demais nomes.
4. Em **Áudio**, escolha a saída e o microfone. O automático prioriza fones de chamada.
   A lista depende do Android. Em alguns aparelhos, o Bluetooth vincula entrada e saída.
   No Android anterior ao 12, o sistema controla a seleção entre dispositivos do mesmo tipo.
5. Toque no vídeo para entrar em tela cheia em paisagem. Toque para exibir os controles.
   **Preencher** ocupa a tela com recorte e **Ajustar** restaura o quadro completo.
   Use dois dedos para ampliar, arraste para mover e toque duas vezes para alternar o zoom.
   Use **Voltar** para voltar ao chat e **Sair** para encerrar a sessão.

O microfone ativo usa um serviço em primeiro plano para continuar durante a troca
de aplicativo. Silencie ou saia da sala para interromper a captura. A [V1 publicada](https://github.com/Jovem-Blood/Concord/releases/tag/v1.3.0)
recebe a tela do desktop e não oferece serviço de chamada em segundo plano. O histórico e as credenciais
de sessão ficam em memória. O APK de debug e a release usam o mesmo identificador
e assinaturas diferentes. Desinstale o debug antes de trocar para a release.

## Transmissão do Android na RC1

A versão 1.4.0 permite enviar vídeo pelo LiveKit
ou Cloudflare. Entre em uma sala e toque em **Transmitir**. Selecione a
tela inteira no diálogo do Android. Feche conteúdo sensível e silencie as
notificações antes de começar. Use **Parar** ou o indicador do
Android para encerrar. Cada nova captura pede autorização.

Não há captura do áudio interno. O microfone tem controle próprio.
A captura de um aplicativo isolado ainda é experimental. No emulador Android 17
o sistema encerrou a projeção ao selecionar o próprio Concord.

Para um teste em aparelho, abra a mesma sala no desktop. Confira se a tela
aparece, troque para outro app, gire o aparelho e retorne. Pare pelo Concord,
inicie outra vez e pare pelo sistema. Confirme que o desktop deixa de receber
vídeo e que o chat permanece conectado. Repita com cada provedor.

## Compilar e testar

Use JDK 21, Android SDK Platform 37.0, Build Tools 37.0.0 e `ANDROID_HOME` ou
`local.properties` com `sdk.dir`. Abra esta pasta no Android Studio ou execute
os comandos nesta pasta. No Windows substitua `bash gradlew` por `.\gradlew.bat`.

```sh
bash gradlew assembleDebug testDebugUnitTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Para usar o servidor de desenvolvimento na máquina ligada ao celular,
execute `adb reverse tcp:3001 tcp:3001` e use `http://127.0.0.1:3001` no app.
A exceção de HTTP é exclusiva do debug e de 127.0.0.1. Para as demais instalações,
use HTTPS, certificado confiável e WebSockets habilitados no proxy.

### Interoperabilidade

Após `pnpm install --frozen-lockfile` na raiz, execute em `apps/android` com Node 24:

```sh
node ../client/node_modules/vitest/vitest.mjs run --globals interop.test.mjs
```

O teste inicia a API em loopback e conecta o RoomSession do desktop ao cliente
Kotlin na JVM. Exercita autorização, sincronização, presença, mensagens nos dois
sentidos e estado de mudo. A mídia é simulada. Sem esse comando, o Gradle pula
apenas o caso que depende do servidor de teste.

Para validar mídia em aparelho, repita com cada provedor configurado no servidor.
Entre no desktop, envie uma mensagem e entre pelo convite no celular. Confira o
histórico, responda e valide os nomes nos dois clientes. Fale alternadamente,
silencie e reative o celular, confirme que apenas a voz dele para durante o mudo.
Compartilhe uma janela no desktop, amplie o vídeo no Android, gire a tela e encerre
a transmissão. Confira se a voz continua. Saia, confira a remoção no desktop e
entre novamente pelo código. Teste também a recusa da permissão de microfone.

## Convites

A versão 1.5.0 aceita `concord://ABCD2345` e
`https://concord.opeixoto.com/ABCD2345`. Confirme o nome e toque em Entrar.
Durante uma chamada, o último convite para outra sala fica pendente até sair.

A web deve servir [assetlinks.json](../client/public/.well-known/assetlinks.json)
em `https://concord.opeixoto.com/.well-known/assetlinks.json` com HTTP 200 e
tipo application/json. Ao trocar a chave, confira o SHA-256 com
`apksigner verify --print-certs` e atualize o arquivo. No Android 12 ou superior,
use `adb shell pm verify-app-links --re-verify com.concord.android` e, após a
verificação, `adb shell pm get-app-links com.concord.android`.

## APK assinado nas releases

Configure estes quatro secrets do GitHub Actions no repositório.

| Secret | Conteúdo |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Arquivo da keystore de produção codificado em Base64, sem quebras de linha |
| `ANDROID_KEYSTORE_PASSWORD` | Senha da keystore |
| `ANDROID_KEY_ALIAS` | Alias da chave privada |
| `ANDROID_KEY_PASSWORD` | Senha da chave privada |

Gere a chave uma vez fora do repositório, por exemplo com
`keytool -genkeypair -keystore concord.jks -storetype JKS -alias concord -keyalg RSA -keysize 3072 -validity 10000`.
Mantenha cópia segura para assinar atualizações. Para configurar o conteúdo do
arquivo com GitHub CLI no Linux, use
`base64 -w0 concord.jks | gh secret set ANDROID_KEYSTORE_BASE64`.
Cadastre os demais com `gh secret set NOME` usando a entrada interativa.

O [workflow existente](../../.github/workflows/release.yml) só executa no push
de uma tag `v*.*.*` igual à versão de `apps/client/package.json` em um commit de
`main`. Tags com sufixo `-rc.N` geram pré-releases sem alterar a versão Latest.
O job Android compila o debug, executa testes e lint. Quando todos os
secrets estão ausentes, a publicação segue apenas com desktop.
Configuração parcial ou assinatura inválida interrompe a release. Com as quatro
variáveis, o runner restaura a chave em arquivo temporário, usa a tag sem o
`v` como `versionName` e `GITHUB_RUN_NUMBER` como `versionCode`, verifica a
assinatura e inclui `Concord-<versão>-android.apk` no mesmo release e no
`SHA256SUMS.txt`. Preserve a progressão do contador ao migrar o workflow.
O APK de debug nunca é publicado.
