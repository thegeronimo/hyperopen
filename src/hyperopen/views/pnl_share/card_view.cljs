(ns hyperopen.views.pnl-share.card-view
  "Dispatches a card data map to its template.

   Adding one of the design's remaining directions is a namespace and one entry
   here, not a change to anything that already works."
  (:require [hyperopen.views.pnl-share.card-data :as card-data]
            [hyperopen.views.pnl-share.templates.neon-arrow :as neon-arrow]
            [hyperopen.views.pnl-share.templates.number-hero :as number-hero]
            [hyperopen.views.pnl-share.templates.solar-courier :as solar-courier]
            [hyperopen.views.pnl-share.templates.solar-eclipse :as solar-eclipse]))

(def ^:private renderer-by-template
  {:neon-arrow neon-arrow/render
   :number-hero number-hero/render
   :solar-courier solar-courier/render
   :solar-eclipse solar-eclipse/render})

(defn card-svg
  "Returns the card as a standalone [:svg ...] tree, 1080x608."
  [card]
  (let [template (card-data/normalize-template (:template card))
        render (get renderer-by-template template neon-arrow/render)]
    (-> (render (assoc card :template template))
        (update 1 assoc :data-template (name template)))))
