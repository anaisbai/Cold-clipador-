# Cold-clipador

Projeto Android inicial em Kotlin + Jetpack Compose.

## Recursos presentes nesta primeira base
- Tela de configurações com 480p, 720p e 1080p.
- Seleção de 30/60 FPS e bitrate de 4 a 8 Mbps.
- Preferência de áudio exibida na interface.
- Preferências de economia de bateria, aviso de temperatura e recuperação.
- Teste preliminar que mostra bateria e taxa de atualização do visor.
- Serviço inicial de captura de tela usando MediaProjection e H.264.

## Limitações importantes desta versão
Esta é uma base inicial de desenvolvimento, não um APK final. O serviço atual grava a 30 FPS e 6 Mbps fixos, sem áudio, e salva no diretório privado do app. A seleção de configurações ainda não está ligada ao gravador. O clipe circular dos últimos 30 segundos, bolha flutuante com pausar/parar, captura de áudio interno/microfone combinado, detecção térmica contínua e recuperação automática real ainda precisam ser implementados. O teste de desempenho é apenas preliminar e não mede FPS de gravação.

Não há garantia de 1080p/60 FPS sem travamentos no Moto G20: isso depende da carga do aparelho, temperatura, versão do Android e codecs disponíveis. Testar no aparelho real é obrigatório antes de declarar estabilidade.

## Compilar
Abra o projeto no Android Studio com JDK 17 e sincronize o Gradle. O workflow do GitHub Actions executa `gradle assembleDebug`.
