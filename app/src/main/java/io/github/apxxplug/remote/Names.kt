package io.github.apxxplug.remote

/** Random chat names: "Swift Otter 42". */
object Names {
    fun random(): String {
        val b = Crypto.random(3).map { it.toInt() and 0xFF }
        return "${ADJ[b[0] % ADJ.size]} ${NOUN[b[1] % NOUN.size]} ${10 + b[2] % 90}"
    }

    private val ADJ = ("Amber Brave Bright Bold Calm Clever Cosmic Crimson Curious Dancing Dizzy Dreamy Eager Electric Fancy Fierce " +
        "Fluffy Frosty Gentle Golden Happy Hidden Humble Jolly Lazy Lucky Lunar Mellow Merry Misty Moody Naughty " +
        "Neon Nimble Noble Pink Playful Proud Purple Quick Quiet Rapid Restless Royal Rusty Shy Silent Silky " +
        "Silver Sleepy Sly Smooth Sneaky Sparkly Spicy Stormy Sunny Sweet Swift Tender Velvet Wild Witty Zesty").split(" ")
    private val NOUN = ("Badger Bear Bee Bunny Cat Cherry Cloud Comet Coyote Crow Deer Dolphin Dragon Eagle Falcon Ferret " +
        "Finch Fox Gecko Hawk Hedgehog Heron Koala Lemur Leopard Lion Lynx Mango Meteor Mink Moth Mouse " +
        "Newt Otter Owl Panda Panther Parrot Peach Pebble Penguin Pixel Plum Puma Quokka Rabbit Raven Robin " +
        "Rocket Seal Shark Sparrow Squirrel Star Swan Tiger Toucan Turtle Viper Walrus Wasp Wolf Wombat").split(" ")
}
