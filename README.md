# ANC Fixo

App Android que mantém o **soundcore Liberty 5** (A3957) em **ANC manual no nível escolhido** (padrão 5).

O fone, ao tirar e pôr de volta no ouvido (detecção de uso), às vezes volta em transparente ou em outro nível.
O app fica em primeiro plano, conectado ao canal serial (RFCOMM) do fone. Toda vez que o fone avisa que mudou
de modo — ou que a consulta periódica de segurança (a cada 3 min; desligada se o formato do estado não for reconhecido) mostra outro modo — ele espera 1,5 s e manda de volta
`ANC manual N`, mantendo os outros ajustes (redução de vento, tipo de transparência).
Como o fone às vezes muda de modo sem avisar (despausar, pôr de volta no ouvido, sair do estojo), o app também
relê o estado 2 s e 8 s depois de cada pista de que o fone mudou: o canal abriu, o áudio do fone ou a música do
celular voltou a tocar, ou o fone mandou algum pacote por conta própria (estado dos lados, bateria, estojo…).
O primeiro pacote de cada tipo aparece no registro; um tipo que chega o tempo todo deixa de contar como pista.

- **Pausar 15 min** (na notificação ou no app): quando você quer o transparente de propósito.
- **Freio**: se o fone insistir (4 correções em 1 min, ex.: um lado fora do ouvido), espera em vez de brigar.
- Religa sozinho depois de reiniciar o celular, se estava ligado.

Não usa internet (nem pede a permissão): só Bluetooth, notificação e serviço em primeiro plano.
Precisa de Android 8 ou mais novo. Projeto independente, sem ligação com a Anker/soundcore;
"soundcore" é marca da Anker, citada só para dizer com qual fone o app funciona.

## Como usar

Ainda não há release publicada: compile e instale (veja [Compilar](#compilar)).

1. Pareie o fone nas configurações de Bluetooth do Android.
2. Abra o app e aceite o que o Android pedir (Bluetooth no Android 12+, notificações no 13+). Se faltar a permissão
   de Bluetooth, use o botão **Permitir** do cartão do topo.
3. Em **Fone**, confira se o Liberty 5 está escolhido (o app já marca um aparelho com "Liberty" no nome) e, em
   **Nível do ANC**, escolha o nível de 1 a 5.
4. Ligue o interruptor do cartão do topo.
5. Se aparecer o aviso de bateria, toque em **Liberar**, para o Android não encerrar o app em segundo plano.

O **Registro**, no fim da tela, mostra o que o app fez e ajuda a relatar um problema. Antes de publicar o texto
copiado, confira: ele pode trazer o nome do fone ou, se o fone não tiver nome, o endereço Bluetooth dele.

## Protocolo

Documentado pelo projeto aberto [OpenSCQ30](https://github.com/Oppzippy/OpenSCQ30) (`lib/src/devices/soundcore/a3957`),
usado só como referência do formato dos pacotes:

| | bytes |
|---|---|
| pacote saída | `08 EE 00 00 00` + comando(2) + tamanho total u16 LE + corpo + soma de 8 bits |
| pacote entrada | `09 FF 00 00 01` + … (mesmo formato) |
| pedir estado | `01 01` (modo de som nos bytes 119–125 do corpo da resposta) |
| aviso de modo | `06 01`, corpo de 7 bytes |
| definir modo | `06 81`, corpo de 7 bytes |

7 bytes de modo: ambiente (0 ANC, 1 transparente, 2 normal) · `nível manual << 4 | adaptativo` · transparência ·
tipo de ANC (0 manual, 1 adaptativo, 2 transporte) · vento · sensibilidade · transporte.

## Compilar

Precisa de um JDK 17 a 24 (`JAVA_HOME`; o Gradle 8.14 não roda em mais novos) e do Android SDK com a plataforma 36
(`sdk.dir` em `local.properties`, ou `ANDROID_HOME`).

```powershell
.\gradlew.bat testDebugUnitTest assembleRelease
adb install -r app\build\outputs\apk\release\app-release.apk
```

Sem chave própria, o release é assinado com a chave de debug da sua máquina para poder ser instalado direto,
sem loja. Para assinar com a chave fixa (a mesma das releases), defina `ANCFIXO_KEYSTORE` (caminho do `.jks`)
e `ANCFIXO_KEYSTORE_SENHA`. Se for atualizar um APK assinado por outra chave, desinstale o antigo antes.

## Versões

O workflow `.github/workflows/versao.yml` testa e compila cada PR para a `main`; a cada merge (push) na `main`
ele gera o APK (`anc-fixo-vX.Y.Z.apk`), guarda como artefato da execução (aba Actions) e, com os secrets da
chave fixa cadastrados, publica uma release com ele:

- **Nome:** a próxima tag livre a partir de `versaoNome` em `gradle.properties` (0.1.2, 0.1.3…). Para pular
  de versão (ex.: 0.2.0), mude `versaoNome`.
- **Código:** o número de commits da `main`, para o Android sempre aceitar a atualização por cima.
- **Chave:** secrets `ANCFIXO_KEYSTORE_BASE64` (o `.jks` em base64, alias `ancfixo`) e `ANCFIXO_KEYSTORE_SENHA`
  (senha do arquivo e da chave). Sem eles não há release: o APK sai só como artefato, assinado com uma chave
  temporária que muda a cada execução, então é preciso desinstalar o app antes de instalar.
  Dá para gerar de novo pela aba Actions (**Run workflow**).

## Limites

- Só um app costuma conseguir abrir o canal do fone, e isso vale entre aparelhos: se não conectar, force a parada do
  app soundcore e desligue o vigia no outro celular ou tablet ligado ao mesmo fone.
- Não dá para distinguir "fone mudou sozinho" de "eu segurei o toque para trocar": use a pausa.
- Feito e testado só com o Liberty 5 (A3957). Outros modelos da Soundcore usam outro formato de estado.
- Os deslocamentos vêm do OpenSCQ30 (firmware 03.90) e continuam valendo no firmware 04.90. Se o firmware
  mudar o formato do estado, o app avisa no registro e segue só pelos avisos `06 01`.

## Licença e créditos

O código é [MIT](LICENSE).

- Os ícones vêm dos [Material Icons](https://github.com/google/material-design-icons), do Google, sob a
  [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0); o do app é o de fone com um cadeado acrescentado.
- O formato dos pacotes foi aprendido com o [OpenSCQ30](https://github.com/Oppzippy/OpenSCQ30) (GPL-3.0), usado só
  como referência; este projeto não inclui código dele.
