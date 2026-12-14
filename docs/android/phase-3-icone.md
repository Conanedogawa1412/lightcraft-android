# LightCraft Android — Phase 3 : icône de l'appli

L'image de l'icône n'est pas dans le dépôt (public) : le workflow Release la lit dans le secret
GitHub `APP_ICON_BASE64` (l'image encodée en base64), la décode dans un fichier temporaire du runner
(supprimé à la fin) et la donne à Gradle par la variable `LIGHTCRAFT_ICON`. Sans secret, l'APK garde
l'icône LightCraft.

## Ce que fait la construction (`app/build.gradle.kts`, tâche `lightcraftIcon…`)

- Garde un carré de l'image, centré (réglable, voir plus bas), le pose sur les 72 dp visibles de la
  couche de 108 dp d'une icône adaptative : le visage, au centre, reste dans le cercle de sécurité
  (66 dp) que garde le masque rond du lanceur Pixel.
- Fond uni : la couleur moyenne du bord de l'image.
- Couche monochrome (les tons de l'image en transparence) pour les icônes à thème d'Android 13+.
- Toutes les densités (mdpi à xxxhdpi), version ronde (`ic_launcher_photo_round`) et icône ronde
  héritée de 48 dp.
- Les ressources s'appellent `ic_launcher_photo*` : ni l'icône LightCraft ni la tâche
  `lightcraftResources` (qui copie `ic_launcher_tile`) ne peuvent les écraser ; le manifeste choisit
  l'une ou l'autre (`${appIcon}`).
- Le nom de l'appli ne change pas.

## Cadrage

Si le visage n'est pas au centre de l'image, décommentez dans `gradle.properties` :
`lightcraft.icon.centerX`, `lightcraft.icon.centerY` (0 à 1) et `lightcraft.icon.zoom` (1 = le plus
grand carré possible ; 1,3 = 30 % plus serré).

## Créer ou remplacer le secret depuis un PC Linux

    base64 -w0 mon-icone.jpg > icone.b64
    gh secret set APP_ICON_BASE64 --repo Conanedogawa1412/lightcraft-android < icone.b64
    rm icone.b64

(ou sur GitHub : Settings › Secrets and variables › Actions › New repository secret, nom
`APP_ICON_BASE64`, valeur : le contenu de `icone.b64`.)
