# Nexo

**Transforme um tablet parado no monitor do seu celular pelo cabo, sem PC, sem depuração USB e sem assinatura.**

O Nexo espelha a tela do celular num tablet, celular antigo ou TV Android. Seu tablet não precisa rodar o jogo, ele só precisa mostrar: quem roda tudo é o celular, e a imagem viaja comprimida pelo cabo USB com pouco atraso.

By @thianmatos

## Para quem é

- Quem tem celular Android simples ou intermediário, sem saída de vídeo por USB-C (Galaxy A, Moto G, Redmi e similares), e um tablet ou celular antigo parado em casa.
- Jogador mobile sem PC nem console, que quer tela maior sem comprar adaptador caro.
- Quem já tentou espelhar por Wi-Fi e achou o atraso desconfortável para jogar.

## Como funciona

Um app só, dois modos: **Transmitir** no celular e **Receber** no tablet ou TV. O mesmo APK vai nos dois aparelhos.

- **Cabo USB (AOA)** é o caminho principal, com o menor atraso. Wi-Fi é reserva e o modo da TV Android.
- Vídeo **H.264 por hardware**, sem buffer: quadro atrasado é descartado, nunca enfileirado.
- Qualidade **Fresco / Equilibrado / Nítido** e **24/30/60 fps**, com bitrate e resolução que baixam sozinhos quando o celular esquenta, para segurar o fps.
- Proporções no receptor: **Esticar**, **Original** do celular sem distorcer e **Cortar 16:9**.
- Toque na tela do receptor esconde e mostra todo o HUD.
- Tela do celular fica **preta** durante a transmissão, com botão **Parar transmissão** no meio.
- **Aviso de bateria baixa** dos dois lados, com faixa na tela grande.
- **Reconexão automática** quando o cabo volta.
- Opcionais, desligados por padrão: **som no receptor** e **toque do receptor** tocando no celular.
- Tema **Sistema / Claro / Escuro**, igual ao Frogg, com a escolha salva.
- Botão **Buscar atualizações** no app, embaixo da assinatura, que avisa quando há versão nova e mostra o que ela traz.

## Instalação

1. Baixe o APK da [release mais recente](https://github.com/thianmatos/Nexo/releases/latest). Baixe só o oficial, desta página.
2. Instale o mesmo APK no celular e no tablet ou TV.
3. Ligue os dois pelo cabo USB, abra **Receber** no tablet e **Transmitir** no celular, aceitando as permissões que o app explicar na primeira abertura.
4. Atualizações instalam por cima, sem desinstalar.

Como o Nexo é distribuído fora da Play Store, o Android pode mostrar um aviso de app não verificado na instalação. Confira que o download veio desta página oficial antes de continuar.

## Limites honestos

- O atraso não é zero. Pelo cabo ele é muito menor que espelhamento Wi-Fi, mas existe.
- Celular fraco esquenta jogando e comprimindo ao mesmo tempo. Os modos Fresco e Equilibrado e a adaptação automática existem por isso.
- O cabo para o tablet não carrega o celular. Fique de olho no aviso de bateria.
- Na TV Android a recepção é por Wi-Fi, com mais atraso que pelo cabo.
- O som no receptor é opcional e alguns jogos bloqueiam a captura do próprio som. Se falhar, o vídeo continua e o som fica no celular.
- O toque do receptor é opcional, pede o serviço de acessibilidade do Nexo e funciona com um dedo por vez, ótimo para menus. Controle cabeado no celular continua sendo o melhor para jogar.
- O Nexo não compartilha o processamento do jogo com o tablet. O celular roda o jogo e o tablet mostra a imagem.
- A compatibilidade do cabo varia conforme os aparelhos e o cabo. Nem todo par de Androids aceita os papéis de host e acessório do USB.

## Permissões

Na primeira abertura o app explica tudo o que pode pedir: captura de tela, USB, aparecer sobre outros apps para a tela preta e o botão de parar, notificações, rede para o modo Wi-Fi/TV e buscar atualizações, e os opcionais de som e toque. Não pede conta e, pelo cabo, a imagem vai direto de um aparelho para o outro.

## Versões

Veja as [releases](https://github.com/thianmatos/Nexo/releases) para baixar e ler o que cada versão traz.
