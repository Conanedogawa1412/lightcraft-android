# Étape A : répartition du travail sur la puce (Tensor G4)

## Inventaire avant l'étape A (lecture du code, branche `release-finale`)

| Tâche | Où elle tournait | Remarques |
|---|---|---|
| Aperçu pendant un geste (brouillon) | GPU (wgpu/Vulkan, périphérique propre créé au premier rendu) | puis **relecture GPU → CPU**, conversion en `Bitmap`, recomposition Compose à chaque image |
| Affichage de l'aperçu | Compose (`Image` + `graphicsLayer`) | copie CPU → texture HWUI à chaque image |
| Étape créative (grain, vignettage créatif, effets) | CPU multi-cœur (rayon) | forçait la relecture des pixels |
| Dématriçage RAW, lecture du fichier | CPU multi-cœur (rayon), résultat gardé en cache (source décodée + `StageCache`) | aucun noyau WGSL de dématriçage dans le moteur |
| Export pleine résolution | GPU si l'image fait moins de 2^24 px (12,5 Mpx : oui), sinon CPU | |
| Détection des visages et des yeux | `android.media.FaceDetector` (CPU, ancien détecteur d'Android) | remplacé à l'étape C |
| Accélérateur IA (TPU du Tensor) | jamais utilisé | NNAPI est obsolète depuis Android 15 ; le TPU n'est accessible qu'avec le Tensor SDK ou Google Play (exclus) |
| Gestes, curseurs | thread UI | les rendus étaient déjà hors du thread UI (`viewRenders`) |
| Fichiers | `Dispatchers.IO` | |

## Répartition appliquée

| Tâche | Puce | Repli |
|---|---|---|
| Aperçu pendant un geste | GPU : le moteur rend sur **le périphérique de la vue** et le résultat reste une texture (`DisplayFrame`) | CPU basse résolution, puis un seul envoi vers la texture |
| Affichage | GPU : surface wgpu créée depuis l'`ANativeWindow` d'une `TextureView` (`crates/android-surface`), dessin d'un triangle plein écran (`apps/lightcraft-android/src/view_surface.rs`) | `Image` Compose si la surface n'est pas prête |
| Zoom, déplacement, balayage | GPU : seul le dessin est refait (`setViewTransform` + `redrawView`), aucun rendu | — |
| Dématriçage RAW, étapes coûteuses | CPU multi-cœur, en cache (inchangé : le moteur n'a pas de dématriçage GPU) | — |
| Export | GPU | CPU |
| IA | voir étape C | CPU |
| Interface | thread UI : aucun calcul d'image | — |
| Fichiers | thread d'arrière-plan | — |

## Cadence

- Les brouillons partent au début d'une image de l'écran (`Choreographer`), toujours avec la dernière valeur du curseur ; une demande dépassée n'est jamais rendue.
- La surface est en mode `Fifo` (synchronisée sur l'écran, 2 images au plus en file) : 60 ou 120 Hz suivant l'écran.
- Le budget de brouillon grandit jusqu'à la taille de la vue tant que le rendu GPU tient en 7 ms (une image à 120 Hz dure 8,3 ms).
- Une seule relecture GPU → CPU, après le rendu net de fin de geste (pour les outils qui lisent la photo), jamais pendant le geste.

## Pourquoi le GPU pouvait ne pas servir sur le Tensor G4

- Le périphérique n'était créé qu'au premier rendu, sur le thread de rendu : l'ouverture de la première photo attendait la compilation des noyaux.
  Il est maintenant créé au lancement, sur un thread à part ; les rendus passent par le CPU tant qu'il n'est pas prêt.
- Toute erreur de validation (par exemple une surface perdue) passait par le gestionnaire du moteur et coupait le GPU pour toute la session.
  Les erreurs de la surface sont maintenant capturées à part (portée d'erreurs wgpu) et n'arrêtent que le dessin en cours.
- Si le GPU est refusé (adaptateur logiciel, moins de 10 tampons de stockage par étage, noyaux non compilés), la raison exacte s'affiche dans les mesures (Préférences › Afficher les temps de rendu : « Rendu : CPU (raison) »).
  Je n'ai pas de Pixel 9 Pro pour vérifier l'initialisation sur le Mali-G715 : c'est la première chose à regarder sur le téléphone.

## Mesures affichées (Préférences › Afficher les temps de rendu)

- Rendu : puce (GPU et son nom, ou CPU et la raison).
- Affichage : surface Vulkan sur le GPU, ou Bitmap et la raison.
- IA : puce utilisée par la détection (étape C).
- Images/s pendant le geste, budget du brouillon.
- Temps par étape : moteur, envoi (pixels du CPU seulement), affichage ; « GPU vers écran, sans copie » quand rien n'est passé par le CPU.
- Les mêmes valeurs sont écrites dans logcat sous l'étiquette `LightCraftPerf`.
